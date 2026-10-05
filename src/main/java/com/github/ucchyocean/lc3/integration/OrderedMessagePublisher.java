package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lunachat.api.AcceptedMessage;
import com.github.ucchyocean.lunachat.api.AcceptedMessageContext;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/** Bounded, per-Paper ordering for messages whose outbound metadata is asynchronous. */
final class OrderedMessagePublisher {
    record Reservation(long id) {}

    record OutboundMessage(AcceptedMessage message, String sourceLanguage,
            Map<String, String> translations, boolean networked) {}

    private static final class Slot {
        private final Reservation reservation;
        private final AcceptedMessage message;
        private String sourceLanguage;
        private final boolean networked;
        private boolean ready;
        private Map<String, String> translations = Map.of();

        private Slot(Reservation reservation, AcceptedMessage message, String sourceLanguage, boolean networked) {
            this.reservation = reservation;
            this.message = message;
            this.sourceLanguage = sourceLanguage;
            this.networked = networked;
        }

        private OutboundMessage outbound() {
            return new OutboundMessage(message, sourceLanguage, translations, networked);
        }
    }

    private final int capacity;
    private final Consumer<OutboundMessage> delivery;
    private final Consumer<String> warning;
    private final ArrayDeque<Slot> ordered = new ArrayDeque<>();
    private final Map<Long, Slot> byId = new HashMap<>();
    private long nextId;
    private boolean draining;
    private boolean closing;
    private boolean closed;

    OrderedMessagePublisher(int capacity, Consumer<OutboundMessage> delivery, Consumer<String> warning) {
        if (capacity < 1) throw new IllegalArgumentException("capacity must be positive");
        this.capacity = capacity;
        this.delivery = Objects.requireNonNull(delivery, "delivery");
        this.warning = Objects.requireNonNull(warning, "warning");
    }

    synchronized Reservation reserve(AcceptedMessage message, String sourceLanguage, boolean networked) {
        Objects.requireNonNull(message, "message");
        if (closing || closed || ordered.size() >= capacity) return null;
        Reservation reservation = new Reservation(++nextId);
        Slot slot = new Slot(reservation, message, sourceLanguage, networked);
        ordered.addLast(slot);
        byId.put(reservation.id(), slot);
        return reservation;
    }

    /** Publishes an unreserved original when the bounded translation-order queue is saturated. */
    boolean publishOriginalOnSaturation(AcceptedMessage message, String sourceLanguage, boolean networked) {
        synchronized (this) {
            if (closing || closed) return false;
        }
        AcceptedMessageContext context = validatedContext(message, sourceLanguage, Map.of());
        warning.accept("LunaChat outbound translation queue is full; publishing this message immediately as "
                + "original text, so it may overtake messages waiting for translation.");
        try {
            delivery.accept(new OutboundMessage(message, context.sourceLanguage(), Map.of(), networked));
        } catch (RuntimeException failure) {
            warning.accept("LunaChat outbound message submission failed ("
                    + failure.getClass().getSimpleName() + ").");
        }
        return true;
    }

    void complete(Reservation reservation, Map<String, String> translations) {
        if (reservation == null) return;
        synchronized (this) {
            Slot slot = byId.get(reservation.id());
            if (slot == null || slot.ready) return;
            AcceptedMessageContext context = validatedContext(slot, translations);
            slot.sourceLanguage = context.sourceLanguage();
            slot.translations = context.translations();
            slot.ready = true;
        }
        drain();
    }

    void fail(Reservation reservation) {
        complete(reservation, Map.of());
    }

    private AcceptedMessageContext validatedContext(Slot slot, Map<String, String> translations) {
        return validatedContext(slot.message, slot.sourceLanguage, translations);
    }

    private AcceptedMessageContext validatedContext(AcceptedMessage message, String sourceLanguage,
            Map<String, String> translations) {
        Map<String, String> variants = translations == null ? Map.of() : translations;
        try {
            return new AcceptedMessageContext(message, sourceLanguage, variants);
        } catch (RuntimeException invalidTranslation) {
            if (!variants.isEmpty()) {
                warning.accept("LunaChat rejected invalid external translation metadata; sending original message ("
                        + invalidTranslation.getClass().getSimpleName() + ").");
            }
            try {
                return new AcceptedMessageContext(message, sourceLanguage, Map.of());
            } catch (RuntimeException invalidSourceLanguage) {
                warning.accept("LunaChat rejected invalid source-language metadata; sending original message.");
                return new AcceptedMessageContext(message, "", Map.of());
            }
        }
    }

    private void drain() {
        synchronized (this) {
            if (draining || closed) return;
            draining = true;
        }
        while (true) {
            Slot slot;
            synchronized (this) {
                slot = ordered.peekFirst();
                if (slot == null || !slot.ready) {
                    if (closing && slot == null) {
                        closed = true;
                        byId.clear();
                    }
                    draining = false;
                    return;
                }
                ordered.removeFirst();
                byId.remove(slot.reservation.id());
            }
            try {
                delivery.accept(slot.outbound());
            } catch (RuntimeException failure) {
                // A failed downstream submission must not strand subsequent messages.
                warning.accept("LunaChat outbound message submission failed ("
                        + failure.getClass().getSimpleName() + ").");
            }
        }
    }

    /** Flushes reserved messages as original text before their network transport is closed. */
    void close() {
        synchronized (this) {
            if (closed || closing) return;
            closing = true;
            for (Slot slot : ordered) {
                slot.translations = Map.of();
                slot.ready = true;
            }
        }
        drain();
    }

    synchronized int pendingCount() {
        return ordered.size();
    }
}
