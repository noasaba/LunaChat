package com.github.ucchyocean.lunachat.velocity;

import com.github.ucchyocean.lunachat.core.network.TranslationPhraseCodec;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationPhraseBook;
import org.slf4j.Logger;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/** Durable single-authority phrasebook, shared by all Paper edges. */
final class VelocityTranslationPhraseStore {
    private record Key(LanguageTag source, LanguageTag target, String text) {}
    private final Path file;
    private final Logger logger;
    private final Map<Key, TranslationPhraseBook.Entry> entries = new LinkedHashMap<>();

    VelocityTranslationPhraseStore(Path directory, Logger logger) throws IOException {
        Files.createDirectories(directory);
        this.file = directory.resolve("translation-phrases.properties");
        this.logger = logger;
        load();
    }

    synchronized TranslationPhraseBook book() {
        return TranslationPhraseBook.of(entries.values());
    }

    synchronized String find(String text, LanguageTag source, LanguageTag target) {
        TranslationPhraseBook.Entry entry = entries.get(new Key(source, target,
                java.text.Normalizer.normalize(text.replace("\r\n", "\n").replace('\r', '\n').strip(),
                        java.text.Normalizer.Form.NFC)));
        return entry == null ? null : entry.translation();
    }

    synchronized TranslationPhraseCodec.State list(int offset) {
        List<TranslationPhraseBook.Entry> all = ordered();
        if (offset > all.size()) return new TranslationPhraseCodec.State("OK", all.size(), List.of());
        int end = Math.min(all.size(), offset + TranslationPhraseCodec.PAGE_SIZE);
        return new TranslationPhraseCodec.State("OK", all.size(), all.subList(offset, end));
    }

    synchronized int reload() throws IOException {
        Map<Key, TranslationPhraseBook.Entry> reloaded = readEntries();
        entries.clear();
        entries.putAll(reloaded);
        return entries.size();
    }

    synchronized TranslationPhraseCodec.State add(TranslationPhraseCodec.Request request) throws IOException {
        TranslationPhraseBook.Entry entry = new TranslationPhraseBook.Entry(LanguageTag.of(request.source()),
                request.text(), LanguageTag.of(request.target()), request.translation());
        Key key = key(entry);
        TranslationPhraseBook.Entry previous = entries.get(key);
        if (previous == null && entries.size() >= TranslationPhraseCodec.MAX_ENTRIES) {
            return new TranslationPhraseCodec.State("FULL", entries.size(), List.of());
        }
        entries.put(key, entry);
        try { save(); }
        catch (IOException failure) {
            if (previous == null) entries.remove(key); else entries.put(key, previous);
            throw failure;
        }
        return new TranslationPhraseCodec.State("OK", entries.size(), List.of());
    }

    synchronized TranslationPhraseCodec.State remove(TranslationPhraseCodec.Request request) throws IOException {
        Key key = new Key(LanguageTag.of(request.source()), LanguageTag.of(request.target()), request.text());
        TranslationPhraseBook.Entry previous = entries.remove(key);
        if (previous == null) return new TranslationPhraseCodec.State("NOT_FOUND", entries.size(), List.of());
        try { save(); }
        catch (IOException failure) { entries.put(key, previous); throw failure; }
        return new TranslationPhraseCodec.State("OK", entries.size(), List.of());
    }

    private void load() throws IOException {
        entries.putAll(readEntries());
    }

    private Map<Key, TranslationPhraseBook.Entry> readEntries() throws IOException {
        if (!Files.exists(file)) return Map.of();
        if (Files.size(file) > 8 * 1024 * 1024) throw new IOException("translation phrase file exceeds 8 MiB");
        Properties properties = new Properties();
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) { properties.load(reader); }
        Map<Key, TranslationPhraseBook.Entry> loaded = new LinkedHashMap<>();
        int invalid = 0;
        for (String property : properties.stringPropertyNames()) {
            if (!property.startsWith("phrase.")) continue;
            try {
                byte[] record = Base64.getUrlDecoder().decode(properties.getProperty(property));
                TranslationPhraseBook.Entry entry = decode(record);
                if (!property.equals(keyName(entry))) throw new IllegalArgumentException("phrase key mismatch");
                if (loaded.size() >= TranslationPhraseCodec.MAX_ENTRIES) {
                    throw new IllegalArgumentException("too many translation phrases");
                }
                if (loaded.put(key(entry), entry) != null) throw new IllegalArgumentException("duplicate phrase");
            } catch (IllegalArgumentException | IOException malformed) {
                invalid++;
            }
        }
        if (invalid > 0) logger.warn("Ignored {} invalid Velocity translation phrase record(s)", invalid);
        return loaded;
    }

    private void save() throws IOException {
        Properties properties = new Properties();
        properties.setProperty("schema", "1");
        for (TranslationPhraseBook.Entry entry : entries.values()) {
            properties.setProperty(keyName(entry), Base64.getUrlEncoder().withoutPadding().encodeToString(encode(entry)));
        }
        Path temporary = Files.createTempFile(file.getParent(), "translation-phrases-", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                properties.store(writer, "LunaChat Velocity shared translation phrasebook");
            }
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
            try { Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally { Files.deleteIfExists(temporary); }
    }

    private List<TranslationPhraseBook.Entry> ordered() {
        return entries.values().stream().sorted(Comparator.comparing((TranslationPhraseBook.Entry entry) -> entry.source().value())
                .thenComparing(entry -> entry.target().value()).thenComparing(TranslationPhraseBook.Entry::text)).toList();
    }

    private static Key key(TranslationPhraseBook.Entry entry) {
        return new Key(entry.source(), entry.target(), entry.text());
    }
    private static String keyName(TranslationPhraseBook.Entry entry) {
        return "phrase." + Base64.getUrlEncoder().withoutPadding().encodeToString(
                (entry.source().value() + "\0" + entry.target().value() + "\0" + entry.text())
                        .getBytes(StandardCharsets.UTF_8));
    }
    private static byte[] encode(TranslationPhraseBook.Entry entry) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(1);
        write(out, entry.source().value()); write(out, entry.target().value());
        write(out, entry.text()); write(out, entry.translation());
        return bytes.toByteArray();
    }
    private static TranslationPhraseBook.Entry decode(byte[] bytes) throws IOException {
        if (bytes.length > 5000) throw new IOException("oversize translation phrase record");
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        if (in.readUnsignedByte() != 1) throw new IOException("unknown translation phrase file record version");
        LanguageTag source = LanguageTag.of(read(in));
        LanguageTag target = LanguageTag.of(read(in));
        String text = read(in);
        String translation = read(in);
        TranslationPhraseBook.Entry entry = new TranslationPhraseBook.Entry(source, text, target, translation);
        if (in.available() != 0) throw new IOException("trailing phrase record data");
        new TranslationPhraseCodec.Request(TranslationPhraseCodec.Action.ADD, 0, entry.source().value(),
                entry.target().value(), entry.text(), entry.translation());
        return entry;
    }
    private static void write(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 1024) throw new IOException("translation phrase field too long");
        out.writeShort(bytes.length); out.write(bytes);
    }
    private static String read(DataInputStream in) throws IOException {
        int length = in.readUnsignedShort();
        if (length > 1024 || length > in.available()) throw new IOException("invalid phrase field length");
        return new String(in.readNBytes(length), StandardCharsets.UTF_8);
    }
}
