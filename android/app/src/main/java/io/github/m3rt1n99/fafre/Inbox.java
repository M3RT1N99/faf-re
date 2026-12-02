package io.github.m3rt1n99.fafre;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.zip.ZipException;

/**
 * The FAF client's inbox (android/README.md, The files): what it brings for a start, written straight into a part in
 * parity/inbox through a write grant on InboxProvider, with no second copy, and the status provider's calls that begin,
 * commit and drop the parts. An entry has a folder there with its part and its record, what its last begin said (its size
 * and MD5) and the id its URI has, which outlive either app's process. This build takes maps (game_data's files):
 * maps/&lt;folder&gt;.zip, which its commit checks and unpacks into the game's vault, the folder whole by one rename (Vault);
 * another kind comes as another Entry. An entry's calls run one at a time, under its lock, as the provider's calls run on
 * its binder threads. No Android in here, for the tests: the grants go through Grants, the room through Room.
 */
final class Inbox {
    /** InboxProvider's: content://AUTHORITY/&lt;kind&gt;/&lt;id&gt; is the part of the entry whose record has that id. */
    static final String AUTHORITY = "io.github.m3rt1n99.fafre.inbox";
    /** game_data's files: the kinds of entries that files_begin takes. */
    static final String FILES = MapEntry.KIND;
    /** What a map's part counts for in the room a begin claims when no server said its size: the client's cap, 512 MiB. */
    static final long UNSAID_BYTES = 512L << 20;

    // The calls, their extras and their answers' names.
    static final String FILES_BEGIN = "files_begin";
    static final String FILES_COMMIT = "files_commit";
    static final String FILES_DROP = "files_drop";
    static final String VERSION = "version";
    static final String ENTRIES = "entries";
    static final String SIZES = "sizes";
    static final String MD5S = "md5s";
    static final String ENTRY = "entry";
    static final String SIZE = "size";
    static final String MAPS_AND_MODS = "maps_and_mods";
    static final String READY_TOO = "ready_too";
    static final String URIS = "uris";
    static final String OFFSETS = "offsets";
    static final String SKIPPED = "skipped";
    static final String UNWANTED = "unwanted";
    static final String READY = "ready";
    static final String ALREADY_READY = "already_ready";
    static final String OFFSET = "offset";

    /** FAF's MD5 of a file, in either case, or none. */
    private static final Pattern MD5 = Pattern.compile("|[0-9A-Fa-f]{32}");
    /** A record's id, which its URI's path ends with. */
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}");
    private static final SecureRandom RANDOM = new SecureRandom();
    /** Each entry's lock, by its folder, for every Inbox of the process. */
    private static final ConcurrentHashMap<String, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    /** Why a call did not do what it was asked: its answer's failure. */
    enum Code {
        /** An extra is not what the contract says. */
        ARGUMENTS,
        /** What a begin is to write, or a commit to unpack, does not fit in the phone's room with the spare (Room). */
        NO_ROOM,
        /** The app's shared storage, or Android's calls for the room, failed. */
        STORAGE,
        /** The entry has no record, and is not in its place: the client begins it again. */
        NO_BEGIN,
        /** The part is shorter than its size: the write goes on from the part's length. */
        SHORT,
        /**
         * The part is longer than its size, of another MD5, no zip that unpacks inside its folder as its directory says, or
         * one of far more entries or bytes than a map has: it is deleted, while its record and URI stay, and the client writes
         * it again from 0.
         */
        CORRUPT,
        /** A map's zip holds no scenario in its folder: the part goes with its record. */
        NO_MAP
    }

    /** A call's failure: its code, its line as the message, SHORT's offset and NO_ROOM's bytes to free. */
    static final class Failure extends Exception {
        final Code code;
        /** SHORT's: the part's length, from which the write goes on. */
        final long offset;
        /** NO_ROOM's: what the player must free on the phone for it to fit, in bytes. */
        final long bytesToFree;

        Failure(Code code, String message) {
            this(code, message, 0, 0);
        }

        private Failure(Code code, String message, long offset, long bytesToFree) {
            super(message);
            this.code = code;
            this.offset = offset;
            this.bytesToFree = bytesToFree;
        }
    }

    /** Android's grants of the parts' URIs (InboxProvider's). */
    interface Grants {
        /** The client that began the part may write it. */
        void grant(String uri);

        /** Nobody may write it any more: its entry's commit passed, or its part was dropped. */
        void revoke(String uri);
    }

    /** What InboxProvider opens a part with, while its entry's lock is held. */
    interface Opener<T> {
        T open(File part) throws IOException;
    }

    /** files_begin's answer: for each entry its part's URI and length, or null and -1 for one that skipped names. */
    static final class Begun {
        final String[] uris;
        final long[] offsets;
        /** The entries whole on the phone already, as the client named them. */
        final List<String> skipped;
        /** A version's entries that the game does not mount: none of the kinds this build takes. */
        final List<String> unwanted = Collections.emptyList();
        /** The begin's version is ready. */
        final boolean ready;

        private Begun(String[] uris, long[] offsets, List<String> skipped, boolean ready) {
            this.uris = uris;
            this.offsets = offsets;
            this.skipped = Collections.unmodifiableList(skipped);
            this.ready = ready;
        }
    }

    /** An entry by its form: its folder in the inbox with its part and its record, and where its kind puts it. */
    abstract static class Entry {
        /** As the client names it: maps/scmp_007.zip. */
        final String name;
        final File folder;
        final File part;
        final File record;

        Entry(String name, File folder, String part) {
            this.name = name;
            this.folder = folder;
            this.part = new File(folder, part);
            record = new File(folder, "record.json");
        }

        /** The first segment of its URIs' paths. */
        abstract String kind();

        /** For a line: the map scmp_007. */
        abstract String what();

        /** Whether the phone has the entry where a start takes it, which leaves its part of no use. */
        abstract boolean inPlace() throws IOException;

        /** What its part counts for in the room a begin claims when no server said its size. */
        abstract long unsaid();

        /** The kind's checks of a part whose length and MD5 passed, and its move into place. */
        abstract void move(Inbox inbox) throws Failure, IOException;
    }

    /** maps/&lt;folder&gt;.zip, the folder by MAP's rule: a map's zip, which its commit unpacks into the game's vault. */
    static final class MapEntry extends Entry {
        static final String KIND = "maps";
        private final Storage mStorage;
        private final String mMap;

        MapEntry(Storage storage, String map) {
            super(KIND + "/" + map + ".zip", new File(folder(storage), map), map + ".zip");
            mStorage = storage;
            mMap = map;
        }

        /** The map entries' folders. */
        static File folder(Storage storage) {
            return new File(storage.inbox(), KIND);
        }

        /** The map entries that have a folder in the inbox. */
        static List<Entry> all(Storage storage) {
            List<Entry> entries = new ArrayList<>();
            String[] names = folder(storage).list();
            if (names != null) {
                for (String name : names) {
                    if (Launch.mapFolder(name)) {
                        entries.add(new MapEntry(storage, name));
                    }
                }
            }
            return entries;
        }

        /** The game's vault's maps, which its init file mounts. */
        private File maps() {
            return new File(GameReport.vault(mStorage), "maps");
        }

        @Override
        String kind() {
            return KIND;
        }

        @Override
        String what() {
            return "the map " + mMap;
        }

        /** In the vault or the SCFA import, with its scenario, as a start checks it (start_needs' map_ready). */
        @Override
        boolean inPlace() {
            return Vault.hasMap(mStorage, maps(), mMap);
        }

        @Override
        long unsaid() {
            return UNSAID_BYTES;
        }

        /**
         * Its zip by the commit's rules (Vault.checkMapZip), the room for it unpacked as the volume takes its entries, then
         * unpacked beside its part, its directory's entries, all of them and no others, each to no more than its size there,
         * and its folder into the vault by one rename (Vault.extractMap, as the game's own downloads), so that a start never
         * sees half of it.
         * Nothing cancels the unpacking: the test app's Cancel is for its jobs, not for the client's calls.
         */
        @Override
        void move(Inbox inbox) throws Failure, IOException {
            Vault.MapZip zip;
            try {
                zip = Vault.checkMapZip(part, mMap);
            } catch (Vault.Missing e) {
                inbox.remove(this);
                throw new Failure(Code.NO_MAP, name + ": " + e.getMessage());
            } catch (ZipException e) {
                throw inbox.corrupt(this, "is no zip that unpacks inside " + mMap + "/: " + e.getMessage());
            }
            inbox.claim("unpacking " + what(), zip.room);
            try {
                Vault.extractMap(part, Storage.mkdirs(maps()), mMap, zip.sizes, Cancellation.NONE);
            } catch (ZipException | Vault.Missing e) {
                // Its entries' own headers, or their data, are not what its directory says.
                throw inbox.corrupt(this, "does not unpack as its directory says: " + e.getMessage());
            }
        }
    }

    /** What a begin does with an entry, found before it changes anything. */
    private static final class Plan {
        /** Its new record; null when the phone has the entry whole. */
        final Record record;
        /** Its part starts over at 0. */
        final boolean over;
        final long offset;
        /** What is left to write, as the room counts it. */
        final long left;

        Plan(Record record, boolean over, long offset, long left) {
            this.record = record;
            this.over = over;
            this.offset = offset;
            this.left = left;
        }
    }

    /** What an entry's last begin said, and the id its URI has: in the entry's folder, written whole by one move. */
    private static final class Record {
        final String entry;
        /** The length a server said, -1 for none. */
        final long size;
        /** FAF's MD5, "" for none. */
        final String md5;
        final String id;

        Record(String entry, long size, String md5, String id) {
            this.entry = entry;
            this.size = size;
            this.md5 = md5;
            this.id = id;
        }

        /** The entry's record; null when it has none, or one that does not read as its record, which a begin writes anew. */
        static Record read(Entry entry) throws IOException {
            byte[] text;
            try {
                text = Files.readAllBytes(entry.record.toPath());
            } catch (NoSuchFileException e) {
                return null;
            }
            try {
                JSONObject json = new JSONObject(new String(text, StandardCharsets.UTF_8));
                Record record = new Record(json.getString("entry"), json.getLong("size"), json.getString("md5"),
                    json.getString("id"));
                return record.entry.equals(entry.name) && ID.matcher(record.id).matches() ? record : null;
            } catch (JSONException e) {
                return null;
            }
        }

        void write(Entry entry) throws IOException {
            String text;
            try {
                text = new JSONObject().put("entry", this.entry).put("size", size).put("md5", md5).put("id", id).toString();
            } catch (JSONException e) {
                throw new IOException(e);
            }
            File part = new File(entry.record.getPath() + ".part");
            GameFiles.write(part, text);
            Files.move(part.toPath(), entry.record.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
    }

    private final Storage mStorage;
    private final Room mRoom;
    private final Grants mGrants;

    Inbox(Storage storage, Room room, Grants grants) {
        mStorage = storage;
        mRoom = room;
        mGrants = grants;
    }

    /**
     * files_begin: each entry's record, its part from where the write goes on, or started over at 0 when an MD5 or a size
     * that both begins name differs or the part is longer than its size, and its URI granted, once the room for what is left
     * is claimed with the spare; an entry whole on the phone is skipped, and what the inbox had of it goes. ARGUMENTS and
     * NO_ROOM change nothing.
     */
    Begun begin(Map<String, ?> extras) throws Failure {
        int version = version(extras.get(VERSION));
        String[] names = strings(extras, ENTRIES, FILES_BEGIN);
        long[] sizes = longs(extras, SIZES);
        String[] md5s = strings(extras, MD5S, FILES_BEGIN);
        if (sizes.length != names.length || md5s.length != names.length) {
            throw arguments(FILES_BEGIN + " has " + names.length + " entries, " + sizes.length + " sizes and " + md5s.length
                + " MD5s, not one of each for each entry");
        }
        List<Entry> entries = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < names.length; ++i) {
            Entry entry = entry(names[i], FILES_BEGIN);
            if (!seen.add(entry.name)) {
                throw arguments(FILES_BEGIN + " has " + entry.name + " twice");
            }
            if (sizes[i] < -1) {
                throw arguments(FILES_BEGIN + "'s size of " + entry.name + " is " + sizes[i] + ", not its length or -1 for none");
            }
            if (!MD5.matcher(md5s[i]).matches()) {
                throw arguments(FILES_BEGIN + "'s MD5 of " + entry.name + " is \"" + md5s[i] + "\", not 32 hex digits or \"\" "
                    + "for none");
            }
            entries.add(entry);
        }
        String[] uris = new String[entries.size()];
        long[] offsets = new long[entries.size()];
        List<String> skipped = new ArrayList<>();
        List<ReentrantLock> locks = lock(entries);
        try {
            Plan[] plans = new Plan[entries.size()];
            List<Entry> writing = new ArrayList<>();
            long left = 0;
            for (int i = 0; i < plans.length; ++i) {
                plans[i] = plan(entries.get(i), sizes[i], md5s[i]);
                if (plans[i].left > 0) {
                    writing.add(entries.get(i));
                    left += plans[i].left;
                }
            }
            if (left > 0) {
                claim(writing.size() == 1 ? writing.get(0).what() : "the download of " + writing.size() + " files", left);
            }
            for (int i = 0; i < plans.length; ++i) {
                Entry entry = entries.get(i);
                Plan plan = plans[i];
                if (plan.record == null) {
                    remove(entry);
                    skipped.add(names[i]);
                    offsets[i] = -1;
                    continue;
                }
                if (plan.over) {
                    Files.deleteIfExists(entry.part.toPath());
                }
                plan.record.write(entry);
                uris[i] = uri(entry, plan.record.id);
                offsets[i] = plan.offset;
                mGrants.grant(uris[i]);
            }
        } catch (IOException e) {
            throw storage(e);
        } finally {
            unlock(locks);
        }
        return new Begun(uris, offsets, skipped, version >= 1 && GameFiles.ready(mStorage, version));
    }

    /**
     * files_commit: the entry's part checked against what its last begin said, or the commit's size where that said none,
     * then by its kind, and moved into place, with its inbox gone; true when it was in its place already (already_ready),
     * as a repeat after a lost answer finds it. The entry's lock is held throughout, so that no begin or drop of it changes
     * the part under the checks, and two commits of it never both unpack.
     */
    boolean commit(Map<String, ?> extras) throws Failure {
        Object given = extras.get(ENTRY);
        if (!(given instanceof String)) {
            throw arguments(FILES_COMMIT + "'s entry is " + (given == null ? "missing" : Launch.described(given))
                + ", not a String");
        }
        Entry entry = entry((String) given, FILES_COMMIT);
        Object said = extras.get(SIZE);
        if (said != null && (!(said instanceof Long) || (Long) said < 0)) {
            throw arguments(FILES_COMMIT + "'s size is " + Launch.described(said) + ", not a long of 0 or more");
        }
        ReentrantLock lock = lock(entry);
        try {
            if (entry.inPlace()) {
                remove(entry);
                return true;
            }
            Record record = Record.read(entry);
            if (record == null) {
                throw new Failure(Code.NO_BEGIN, entry.name + " has no begin: files_begin starts its part at 0");
            }
            long size = record.size >= 0 ? record.size : said != null ? (Long) said : -1;
            long length = entry.part.length();
            if (length < size) {
                throw new Failure(Code.SHORT, entry.name + " has " + length + " of its " + size + " bytes", length, 0);
            }
            if (size >= 0 && length > size) {
                throw corrupt(entry, "has " + length + " bytes, more than its " + size);
            }
            if (!entry.part.isFile()) {
                throw corrupt(entry, "has nothing written");
            }
            if (!record.md5.isEmpty()) {
                String md5 = md5(entry.part);
                if (!md5.equalsIgnoreCase(record.md5)) {
                    throw corrupt(entry, "has the MD5 " + md5 + ", not " + record.md5);
                }
            }
            entry.move(this);
            remove(entry);
            return false;
        } catch (IOException e) {
            throw storage(e);
        } finally {
            lock.unlock();
        }
    }

    /**
     * files_drop: the parts of its entries, and with maps_and_mods every part that is no version's, with their records and
     * grants. Each waits for a commit of its entry that runs, which leaves its part or nothing.
     */
    void drop(Map<String, ?> extras) throws Failure {
        for (String name : new String[] {VERSION, READY_TOO}) {
            if (extras.containsKey(name)) {
                throw arguments(FILES_DROP + " takes no " + name + ": game_data's files names " + FILES + " alone");
            }
        }
        String[] names = extras.get(ENTRIES) != null ? strings(extras, ENTRIES, FILES_DROP) : new String[0];
        Object all = extras.get(MAPS_AND_MODS);
        if (all != null && !(all instanceof Boolean)) {
            throw arguments(FILES_DROP + "'s " + MAPS_AND_MODS + " is " + Launch.described(all) + ", not a boolean");
        }
        List<Entry> entries = new ArrayList<>();
        for (String name : names) {
            entries.add(entry(name, FILES_DROP));
        }
        if (Boolean.TRUE.equals(all)) {
            entries.addAll(MapEntry.all(mStorage));
        }
        try {
            for (Entry entry : entries) {
                ReentrantLock lock = lock(entry);
                try {
                    remove(entry);
                } finally {
                    lock.unlock();
                }
            }
        } catch (IOException e) {
            throw storage(e);
        }
    }

    /**
     * The part that a URI's path names, &lt;kind&gt;/&lt;id&gt;, opened by {@code opener} while its entry's lock is held: found
     * by the records, whose ids the URIs have, never by the path as a file's. FileNotFoundException when no record has the
     * id, as after its entry's commit or a drop of its part.
     */
    static <T> T open(Storage storage, List<String> path, Opener<T> opener) throws IOException {
        if (path.size() == 2 && MapEntry.KIND.equals(path.get(0)) && ID.matcher(path.get(1)).matches()) {
            for (Entry entry : MapEntry.all(storage)) {
                if (!hasId(entry, path.get(1))) {
                    continue;
                }
                ReentrantLock lock = lock(entry);
                try {
                    // Again under its lock: a commit or a drop may have taken the record meanwhile.
                    if (hasId(entry, path.get(1))) {
                        return opener.open(entry.part);
                    }
                } finally {
                    lock.unlock();
                }
            }
        }
        throw new FileNotFoundException("the inbox has no part of " + String.join("/", path)
            + ": files_begin gives its entry one");
    }

    /** game_data's inbox_bytes: the client's map parts in the inbox, in bytes. */
    static long bytes(Storage storage) {
        long bytes = 0;
        for (Entry entry : MapEntry.all(storage)) {
            bytes += entry.part.length();
        }
        return bytes;
    }

    /** What a begin does with {@code entry} of the begin's {@code size} and {@code md5}, which its lock holds. */
    private static Plan plan(Entry entry, long size, String md5) throws IOException {
        if (entry.inPlace()) {
            return new Plan(null, false, -1, 0);
        }
        Record kept = Record.read(entry);
        long length = entry.part.length();
        // A part with no record is nobody's; one whose MD5 or size both begins name, and differ, is another file's.
        boolean over = kept == null ? length > 0
            : differ(kept.md5, md5) || kept.size >= 0 && size >= 0 && kept.size != size;
        over |= size >= 0 && length > size;
        long offset = over ? 0 : length;
        return new Plan(new Record(entry.name, size, md5, kept != null ? kept.id : newId()), over, offset,
            size >= 0 ? size - offset : entry.unsaid());
    }

    private static boolean differ(String kept, String given) {
        return !kept.isEmpty() && !given.isEmpty() && !kept.equalsIgnoreCase(given);
    }

    /** NO_ROOM unless {@code bytes} of {@code what} fit in the phone's room with the spare, which is claimed (Room). */
    private void claim(String what, long bytes) throws Failure, IOException {
        try {
            mRoom.claim(what, bytes);
        } catch (Room.NoRoom e) {
            throw new Failure(Code.NO_ROOM, e.getMessage(), 0, e.toFree);
        }
    }

    /** CORRUPT, for a part that is deleted while its record and URI stay: the client writes it again from 0. */
    private Failure corrupt(Entry entry, String why) throws IOException {
        Files.deleteIfExists(entry.part.toPath());
        return new Failure(Code.CORRUPT, entry.name + " " + why + ": its part is deleted, to be written again from 0");
    }

    /**
     * The entry's inbox gone, its lock held: its record first, so that its URI opens no more, then its grant, then its folder
     * with the part and what a commit left there.
     */
    private void remove(Entry entry) throws IOException {
        Record record = Record.read(entry);
        Files.deleteIfExists(entry.record.toPath());
        if (record != null) {
            mGrants.revoke(uri(entry, record.id));
        }
        Storage.deleteTree(entry.folder);
        if (entry.folder.exists()) {
            throw new IOException("cannot delete " + entry.folder);
        }
    }

    /** An entry by its form, of a kind that game_data's files names; ARGUMENTS for any other. */
    private Entry entry(String name, String call) throws Failure {
        String prefix = MapEntry.KIND + "/";
        if (name.startsWith(prefix) && name.endsWith(".zip")) {
            String map = name.substring(prefix.length(), name.length() - ".zip".length());
            if (!Launch.mapFolder(map)) {
                throw arguments(call + "'s entry " + name + " names no map folder (" + Launch.MAP_TAKES + ")");
            }
            return new MapEntry(mStorage, map);
        }
        if (name.startsWith("mods/") || name.startsWith("game/")) {
            throw arguments(call + "'s entry " + name + " is of a kind that game_data's files does not name: this build takes "
                + FILES + " alone");
        }
        throw arguments(call + "'s entry " + name + " is of none of the forms game/<version>/<name>, maps/<folder>.zip and "
            + "mods/<uid>/<file>");
    }

    /** files_begin's version: 0, also without one, when no entry is a version's. */
    private static int version(Object given) throws Failure {
        if (given == null) {
            return 0;
        }
        if (!(given instanceof Integer) || (Integer) given < 0) {
            throw arguments(FILES_BEGIN + "'s version is " + Launch.described(given) + ", not an int of 0 or more");
        }
        return (Integer) given;
    }

    /** The String[] extra {@code name} of {@code call}, without a null. */
    private static String[] strings(Map<String, ?> extras, String name, String call) throws Failure {
        Object given = extras.get(name);
        if (!(given instanceof String[])) {
            throw arguments(call + "'s " + name + " is " + (given == null ? "missing" : Launch.described(given)) + ", not a "
                + "String[]");
        }
        String[] strings = ((String[]) given).clone();
        for (int i = 0; i < strings.length; ++i) {
            if (strings[i] == null) {
                throw arguments(call + "'s " + name + " has null at index " + i);
            }
        }
        return strings;
    }

    /** files_begin's long[] extra {@code name}. */
    private static long[] longs(Map<String, ?> extras, String name) throws Failure {
        Object given = extras.get(name);
        if (!(given instanceof long[])) {
            throw arguments(FILES_BEGIN + "'s " + name + " is " + (given == null ? "missing" : Launch.described(given))
                + ", not a long[]");
        }
        return ((long[]) given).clone();
    }

    private static Failure arguments(String why) {
        return new Failure(Code.ARGUMENTS, why);
    }

    private static Failure storage(IOException e) {
        return new Failure(Code.STORAGE, e.getMessage() != null ? e.getMessage() : e.toString());
    }

    private static boolean hasId(Entry entry, String id) throws IOException {
        Record record = Record.read(entry);
        return record != null && record.id.equals(id);
    }

    /** The URI of the entry's part whose record has {@code id}. */
    private static String uri(Entry entry, String id) {
        return "content://" + AUTHORITY + "/" + entry.kind() + "/" + id;
    }

    private static String newId() {
        byte[] id = new byte[16];
        RANDOM.nextBytes(id);
        return Callers.hex(id);
    }

    private static String md5(File file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[1 << 16];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
        }
        return Callers.hex(digest.digest());
    }

    /** The entry's lock, held once this returns. */
    private static ReentrantLock lock(Entry entry) {
        ReentrantLock lock = LOCKS.computeIfAbsent(entry.folder.getAbsolutePath(), path -> new ReentrantLock());
        lock.lock();
        return lock;
    }

    /**
     * The entries' locks, held once this returns: taken in one order, so that two begins of the same entries never wait for
     * each other.
     */
    private static List<ReentrantLock> lock(List<Entry> entries) {
        List<Entry> ordered = new ArrayList<>(entries);
        ordered.sort(Comparator.comparing(entry -> entry.folder.getAbsolutePath()));
        List<ReentrantLock> locks = new ArrayList<>();
        for (Entry entry : ordered) {
            locks.add(lock(entry));
        }
        return locks;
    }

    private static void unlock(List<ReentrantLock> locks) {
        for (int i = locks.size() - 1; i >= 0; --i) {
            locks.get(i).unlock();
        }
    }
}
