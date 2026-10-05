package com.github.ucchyocean.lunachat.core.network;

import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationPhraseBook;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Bounded authenticated phrasebook management protocol. */
public final class TranslationPhraseCodec {
    public static final int PAGE_SIZE = 20;
    public static final int MAX_ENTRIES = 2048;
    private static final int MAX_FIELD_BYTES = 1024;

    public enum Action { LIST, ADD, REMOVE }
    public record Request(Action action, int offset, String source, String target, String text, String translation) {
        public Request {
            if (action == null) throw new IllegalArgumentException("phrase action is required");
            if (offset < 0 || offset > MAX_ENTRIES) throw new IllegalArgumentException("phrase offset is outside bounds");
            source = language(source, action != Action.LIST, "source language");
            target = language(target, action != Action.LIST, "target language");
            text = field(text, action != Action.LIST, "source phrase");
            translation = field(translation, action == Action.ADD, "translation phrase");
        }
        public static Request list(int offset) { return new Request(Action.LIST, offset, "", "", "", ""); }
        public static Request add(TranslationPhraseBook.Entry entry) {
            return new Request(Action.ADD, 0, entry.source().value(), entry.target().value(), entry.text(), entry.translation());
        }
        public static Request remove(LanguageTag source, LanguageTag target, String text) {
            return new Request(Action.REMOVE, 0, source.value(), target.value(), text, "");
        }
    }
    public record State(String status, int total, List<TranslationPhraseBook.Entry> entries) {
        public State {
            if (status == null || status.length() > 24) throw new IllegalArgumentException("invalid phrase state status");
            if (total < 0 || total > MAX_ENTRIES) throw new IllegalArgumentException("phrase count is outside bounds");
            entries = List.copyOf(entries);
            if (entries.size() > PAGE_SIZE || entries.size() > total) {
                throw new IllegalArgumentException("phrase page is outside bounds");
            }
        }
    }

    public byte[] encodeRequest(Request request) {
        return write(out -> {
            out.writeByte(1);
            out.writeByte(request.action().ordinal());
            out.writeShort(request.offset());
            string(out, request.source()); string(out, request.target());
            string(out, request.text()); string(out, request.translation());
        });
    }

    public Request decodeRequest(byte[] payload) throws IOException {
        return read(payload, in -> {
            version(in);
            int action = in.readUnsignedByte();
            if (action >= Action.values().length) throw new IOException("unknown translation phrase action");
            int offset = in.readUnsignedShort();
            String source = string(in), target = string(in), text = string(in), translation = string(in);
            end(in);
            try { return new Request(Action.values()[action], offset, source, target, text, translation); }
            catch (IllegalArgumentException invalid) { throw new IOException("invalid translation phrase request", invalid); }
        });
    }

    public byte[] encodeState(State state) {
        return write(out -> {
            out.writeByte(1);
            string(out, state.status());
            out.writeShort(state.total());
            out.writeByte(state.entries().size());
            for (TranslationPhraseBook.Entry entry : state.entries()) {
                string(out, entry.source().value()); string(out, entry.target().value());
                string(out, entry.text()); string(out, entry.translation());
            }
        });
    }

    public State decodeState(byte[] payload) throws IOException {
        return read(payload, in -> {
            version(in);
            String status = string(in);
            int total = in.readUnsignedShort();
            int count = in.readUnsignedByte();
            if (count > PAGE_SIZE) throw new IOException("translation phrase page is too large");
            java.util.ArrayList<TranslationPhraseBook.Entry> entries = new java.util.ArrayList<>(count);
            try {
                for (int i = 0; i < count; i++) {
                    LanguageTag source = LanguageTag.of(string(in));
                    LanguageTag target = LanguageTag.of(string(in));
                    String text = string(in);
                    String translation = string(in);
                    entries.add(new TranslationPhraseBook.Entry(source, text, target, translation));
                }
                end(in);
                return new State(status, total, entries);
            } catch (IllegalArgumentException invalid) {
                throw new IOException("invalid translation phrase state", invalid);
            }
        });
    }

    private static String language(String value, boolean required, String name) {
        if (!required && (value == null || value.isBlank())) return "";
        return LanguageTag.parse(value).orElseThrow(() -> new IllegalArgumentException("invalid " + name)).value();
    }
    private static String field(String value, boolean required, String name) {
        String text = value == null ? "" : value.strip();
        if ((required && text.isEmpty()) || text.codePointCount(0, text.length()) > 256
                || text.getBytes(StandardCharsets.UTF_8).length > MAX_FIELD_BYTES) {
            throw new IllegalArgumentException(name + " is empty or too long");
        }
        return text;
    }
    @FunctionalInterface private interface Writer { void write(DataOutputStream out) throws IOException; }
    @FunctionalInterface private interface Reader<T> { T read(DataInputStream in) throws IOException; }
    private static byte[] write(Writer writer) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            writer.write(out); out.flush();
            if (bytes.size() > 65535) throw new IllegalArgumentException("translation phrase payload too large");
            return bytes.toByteArray();
        } catch (IOException impossible) { throw new IllegalStateException(impossible); }
    }
    private static <T> T read(byte[] payload, Reader<T> reader) throws IOException {
        if (payload == null || payload.length == 0 || payload.length > 65535) throw new IOException("invalid phrase payload length");
        return reader.read(new DataInputStream(new ByteArrayInputStream(payload)));
    }
    private static void version(DataInputStream in) throws IOException {
        if (in.readUnsignedByte() != 1) throw new IOException("unknown translation phrase payload version");
    }
    private static void string(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_FIELD_BYTES) throw new IllegalArgumentException("translation phrase field too long");
        out.writeShort(bytes.length); out.write(bytes);
    }
    private static String string(DataInputStream in) throws IOException {
        int length = in.readUnsignedShort();
        if (length > MAX_FIELD_BYTES || length > in.available()) throw new IOException("invalid phrase field length");
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(in.readNBytes(length))).toString();
        } catch (java.nio.charset.CharacterCodingException malformed) {
            throw new IOException("invalid UTF-8 in phrase payload", malformed);
        }
    }
    private static void end(DataInputStream in) throws IOException {
        if (in.available() != 0) throw new IOException("trailing translation phrase data");
    }
}
