package io.github.m3rt1n99.fafre;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * The maps and M28AI versions a replay needs, as tools/parity-data/shard.py gets them: a map
 * the user's SCFA install has (maps/, mounted by the init file) is used from there; any other
 * comes from FAF's map vault into a per-run vault folder. The game's own vault gets the map and
 * the mods a launcher's start names (Preparation) the same way. Their zips, M28AI's too, unpack
 * beside them in downloads/, out of the vaults and the cache, which a folder joins whole and an
 * older one of its name leaves whole (place): a process that ends meanwhile, or a Cancel, leaves no
 * half of one where the game or the next fetch would take it for whole. A map zip that the FAF client
 * brings (Inbox) unpacks so too, beside its part in the inbox, once the commit's checks passed (checkMapZip),
 * and only as its directory says.
 */
final class Vault {
    /** FAF has no such map or mod: its file holds none of the name or uid asked for. */
    static final class Missing extends IOException {
        Missing(String message) {
            super(message);
        }
    }

    /** A mod's uid in its mod_info.lua: {@code uid = "..."}. */
    private static final Pattern MOD_UID = Pattern.compile("^\\s*uid\\s*=\\s*[\"']([^\"'\\r\\n]+)[\"']", Pattern.MULTILINE);
    /** How the folder of a map that FAF's map generator made begins. */
    static final String GENERATED_MAP = "neroxis_map_generator_";
    /** A zip's end of its central directory: its signature and its size without its comment. */
    private static final int END_SIGNATURE = 0x06054b50;
    private static final int END_SIZE = 22;
    /**
     * ZIP64's end of the central directory and its size without its extensible data, and its locator right before the zip's
     * own end.
     */
    private static final int ZIP64_END_SIGNATURE = 0x06064b50;
    private static final int ZIP64_END_SIZE = 56;
    private static final int ZIP64_LOCATOR_SIGNATURE = 0x07064b50;
    private static final int ZIP64_LOCATOR_SIZE = 20;
    /** An entry's header in the central directory, and its size without its name, extra field and comment. */
    private static final int CENTRAL_SIGNATURE = 0x02014b50;
    private static final int CENTRAL_SIZE = 46;
    /** "Version made by"'s system of an entry whose external attributes hold a Unix mode, and that mode's type of a link. */
    private static final int MADE_BY_UNIX = 3;
    private static final int MODE_TYPE = 0xF000;
    private static final int MODE_LINK = 0xA000;
    /**
     * The most entries of a map zip that the FAF client brings, and the most folders that its names make: far more than a
     * map has. Each takes a block at least where it unpacks, and its time under its entry's lock.
     */
    private static final int MOST_MAP_ENTRIES = 10_000;
    /**
     * The most bytes of a name of a map zip's entry: far more than a map's, of a few dozen, or a generated map's, of up to
     * about 300. The checks keep each name until it unpacks.
     */
    private static final int MOST_NAME_BYTES = 1024;
    /**
     * The most bytes of a file's or a folder's name in a map zip's names, between their "/": NAME_MAX of f2fs and ext4, where
     * Android keeps the app's files. A longer one would fail only where it unpacks, as if the phone's storage had.
     */
    private static final int MOST_PART_BYTES = 255;
    /**
     * The most bytes of a map zip's central directory: far more than a map's, of a few kilobytes, and more than its most
     * entries with their longest names take. ZipFile holds it whole in memory, which extra fields and comments could fill.
     */
    private static final int MOST_DIRECTORY_BYTES = 16 << 20;
    /**
     * The most bytes that a block has on the volumes where Android keeps the app's files: f2fs's block is the kernel's page,
     * 4 KiB, or 16 KiB on a 16 KB-page device, the most that Android takes, and ext4's is 4 KiB.
     */
    private static final long BLOCK_BYTES = 16 << 10;
    /**
     * The most room that a map unpacked may take, 4.6 EB: more than any phone holds, and far below where its claim with the
     * spare, or the line that says it, would pass what a long holds.
     */
    private static final long MOST_ROOM = 1L << 62;

    private Vault() {
    }

    /** The cached map folder for {@code folder}, downloaded when missing; null when SCFA has it. */
    static File map(Storage storage, String folder, GameFiles.Log log) throws IOException {
        if (inScfa(storage, folder)) {
            return null;
        }
        return fetchMap(storage, storage.maps(), folder, log, Http.WITH_RETRIES, null);
    }

    /** Whether the user's SCFA has the map {@code folder} (maps/, which every init file mounts). */
    static boolean inScfa(Storage storage, String folder) {
        return mapIn(new File(storage.scfa, "maps"), folder) != null;
    }

    /**
     * Whether the phone has the map {@code folder} for a game whose vault's maps are {@code maps}, as a start checks it: the
     * user's SCFA or that vault has it, with its scenario.
     */
    static boolean hasMap(Storage storage, File maps, String folder) {
        return inScfa(storage, folder) || mapIn(maps, folder) != null;
    }

    /** The map {@code folder} in {@code maps}, its name in any case, with its scenario; null when it is not there. */
    static File mapIn(File maps, String folder) {
        File have = Storage.findChild(maps, folder);
        return have != null && hasScenario(have) ? have : null;
    }

    /**
     * Whether {@code folder} is a map of FAF's map generator (neroxis_map_generator_...), which FAF's clients make on the
     * computer that plays it, from the seed and the options its name holds: FAF's map vault has none.
     */
    static boolean generatedMap(String folder) {
        return folder.regionMatches(true, 0, GENERATED_MAP, 0, GENERATED_MAP.length());
    }

    /**
     * The map {@code folder} in {@code maps}, from FAF's map vault when it is not there yet; a generated map that is not
     * there is Missing before any request.
     */
    static File fetchMap(Storage storage, File maps, String folder, GameFiles.Log log, Http.Downloads downloads,
            Http.Progress progress) throws IOException {
        File have = mapIn(maps, folder);
        if (have != null) {
            return have;
        }
        if (generatedMap(folder)) {
            throw new Missing("generated maps cannot be played on the phone yet: FAF's map generator makes each on the "
                + "computer that plays it, and FAF's map vault has none");
        }
        File zip = new File(storage.downloads(), folder + ".zip");
        log.step("Downloading map " + folder);
        downloads.download(Http.MAP_URL + Http.quote(folder) + ".zip", zip, progress);
        try {
            return extractMap(zip, maps, folder, null, Cancellation::check);
        } finally {
            zip.delete();
        }
    }

    /**
     * The mod {@code uid} in the game's vault {@code mods}: the folder there whose mod_info.lua has it, or else FAF's
     * {@code file} of it (content.faforever.com/mods/; null when the start names none), which must hold that uid, as the
     * zip's own folder, in place of an older version there.
     */
    static File fetchMod(Storage storage, File mods, String uid, String file, GameFiles.Log log, Http.Downloads downloads,
            Http.Progress progress) throws IOException {
        File have = modWithUid(mods, uid);
        if (have != null) {
            return have;
        }
        if (file == null) {
            throw new Missing("the phone has no mod " + uid + ", and the start names no file of it");
        }
        File zip = new File(storage.downloads(), uid + ".zip");
        log.step("Downloading mod " + file);
        downloads.download(Http.MOD_URL + Http.quote(file), zip, progress);
        File raw = unpacked(zip);
        try {
            Storage.deleteTree(raw);
            unzip(zip, raw, null, Cancellation::check);
            File found = findModInfo(raw);
            if (found == null) {
                throw new Missing(file + " holds no mod_info.lua");
            }
            String held = modUid(new File(found, "mod_info.lua"));
            if (!uid.equalsIgnoreCase(held)) {
                throw new Missing(file + " holds the mod " + held + ", not " + uid);
            }
            File path = new File(mods, found.equals(raw) ? uid : found.getName());
            place(found, path, zip);
            return path;
        } finally {
            Storage.deleteTree(raw);
            zip.delete();
        }
    }

    /** The folder of {@code mods} whose mod_info.lua has {@code uid}, in any case; null when none has. */
    static File modWithUid(File mods, String uid) throws IOException {
        File[] folders = mods.listFiles(File::isDirectory);
        if (folders != null) {
            for (File folder : folders) {
                File info = new File(folder, "mod_info.lua");
                if (info.isFile() && uid.equalsIgnoreCase(modUid(info))) {
                    return folder;
                }
            }
        }
        return null;
    }

    /** The uid in a mod_info.lua, or null without one. */
    static String modUid(File modInfo) throws IOException {
        Matcher uid = MOD_UID.matcher(new String(Files.readAllBytes(modInfo.toPath()), StandardCharsets.UTF_8));
        return uid.find() ? uid.group(1) : null;
    }

    /**
     * The cached M28AI mod folder of {@code version}, downloaded when missing. The cache takes any folder with a mod_info.lua
     * for whole, so its zip unpacks beside it as the vaults' do, which the replay test's Cancel can stop half way.
     */
    static File m28(Storage storage, int version, GameFiles.Log log, Http.Downloads downloads) throws IOException {
        String tag = String.format(Locale.ROOT, "m28ai.v%04d", version);
        File dir = new File(storage.m28(), tag);
        File found = findModInfo(dir);
        if (found != null) {
            return found;
        }
        File zip = new File(storage.downloads(), tag + ".zip");
        log.step("Downloading M28AI v" + version);
        downloads.download(Http.MOD_URL + tag + ".zip", zip, null);
        File raw = unpacked(zip);
        try {
            Storage.deleteTree(raw);
            unzip(zip, raw, null, Cancellation::check);
            if (findModInfo(raw) == null) {
                throw new IOException(tag + ".zip holds no mod_info.lua");
            }
            place(raw, dir, zip);
        } finally {
            Storage.deleteTree(raw);
            zip.delete();
        }
        return findModInfo(dir);
    }

    /** Where {@code zip}'s files unpack: beside it, out of the vaults. */
    static File unpacked(File zip) {
        return new File(zip.getPath() + ".unpacked");
    }

    /**
     * {@code source}, unpacked beside {@code zip}, as {@code path} in a vault or the cache, in place of a folder of that name
     * there: by renames alone, the older folder first out beside the zip, where it goes, so that a process that ends
     * meanwhile leaves there the older folder or the new one whole, or neither. A deletion in place would leave half of the
     * older one, its mod_info.lua perhaps among what is left.
     */
    private static void place(File source, File path, File zip) throws IOException {
        File older = new File(zip.getPath() + ".older");
        Storage.deleteTree(older);
        if (path.exists() && !path.renameTo(older)) {
            throw new IOException("cannot move " + path + " to " + older);
        }
        try {
            if (!source.renameTo(path)) {
                throw new IOException("cannot move " + source + " to " + path);
            }
        } finally {
            Storage.deleteTree(older);
        }
    }

    /**
     * The map zip's folder that holds the scenario file, as {@code maps/<folder>} (common.py
     * extract_map): the names may differ in case alone, and the folder need not be at the top.
     * {@code sizes}: what of it unpacks (unzip); {@code stop}: what stops the unpacking.
     */
    static File extractMap(File zip, File mapsDir, String folder, Map<String, Long> sizes, Cancellation.Check stop)
            throws IOException {
        File raw = unpacked(zip);
        try {
            Storage.deleteTree(raw);
            unzip(zip, raw, sizes, stop);
            List<File> found = new ArrayList<>();
            collectMapFolders(raw, found);
            List<File> named = new ArrayList<>();
            for (File dir : found) {
                if (dir.getName().equalsIgnoreCase(folder)) {
                    named.add(dir);
                }
            }
            if (named.size() != 1 && found.size() != 1) {
                throw new Missing("no one map folder " + folder + " in the map zip (" + found.size() + " with a scenario file)");
            }
            File path = new File(mapsDir, folder);
            place(named.size() == 1 ? named.get(0) : found.get(0), path, zip);
            return path;
        } finally {
            Storage.deleteTree(raw);
        }
    }

    static boolean hasScenario(File dir) {
        String[] names = dir.list();
        if (names != null) {
            for (String name : names) {
                if (isScenario(name)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether a map folder's file of that name is its scenario, in any case. */
    private static boolean isScenario(String name) {
        return name.toLowerCase(Locale.ROOT).endsWith("_scenario.lua");
    }

    /** A map zip that the commit's checks passed (checkMapZip): what its unpacking may write, and the room that takes. */
    static final class MapZip {
        /**
         * Its entries' bytes unpacked, as its directory says them, by their exact names in its directory's order: what its
         * unpacking writes, all of it.
         */
        final Map<String, Long> sizes;
        /**
         * The room that its unpacking takes on the volume, in bytes, in blocks of BLOCK_BYTES: each file its bytes in whole
         * blocks and a block more, for its node, as f2fs, Android's usual volume, gives each file one, and each folder that
         * it makes a block, the one that it unpacks into among them. The few blocks more that f2fs gives a folder of many
         * names, or a file of many megabytes for their addresses, are the spare's.
         */
        final long room;

        private MapZip(Map<String, Long> sizes, long room) {
            this.sizes = Collections.unmodifiableMap(sizes);
            this.room = room;
        }
    }

    /** A folder that a map zip's names make where it unpacks, and the folders that they make in it, by their names. */
    private static final class Folder {
        final Map<String, Folder> folders = new HashMap<>();
    }

    /**
     * A map zip that the FAF client brings (Inbox's commit), checked before it unpacks: its central directory has
     * MOST_DIRECTORY_BYTES at most, MOST_MAP_ENTRIES entries at most, names of MOST_NAME_BYTES at most with file and folder
     * names of MOST_PART_BYTES at most, and no link (checkDirectory); it opens as a zip,
     * and ZipFile lists the entries of that directory; its names and comments are UTF-8 (notUtf8); each of its entries lies
     * inside {@code <folder>/}, in any case, with no absolute path, no "..", no "\", and no two have one name, and its names
     * make MOST_MAP_ENTRIES folders at most (ZipException: a Zip Slip is a corrupt file, and so is a zip that says more than
     * any phone holds); and the folder holds its scenario (Missing).
     */
    static MapZip checkMapZip(File zip, String folder) throws IOException {
        int headers = checkDirectory(zip);
        Map<String, Long> sizes = new LinkedHashMap<>();
        Folder root = new Folder();
        int folders = 0;
        // The folder that it unpacks into.
        long blocks = 1;
        boolean scenario = false;
        // ZipFile decodes the names and the comments as it opens or as it lists them, by its version.
        try (ZipFile file = new ZipFile(zip)) {
            // What unpacks is what ZipFile lists. One that found the directory otherwise than Java 8's and 17's do
            // (centralDirectory) would list another directory's entries, which no check read: of another count, CORRUPT.
            if (file.size() != headers) {
                throw new ZipException("ZipFile lists " + file.size() + " entries of it, not the " + headers + " of its central "
                    + "directory");
            }
            for (Enumeration<? extends ZipEntry> entries = file.entries(); entries.hasMoreElements(); ) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                List<String> path = Arrays.asList(name.split("/", -1));
                if (path.size() < 2 || !path.get(0).equalsIgnoreCase(folder) || path.contains("..") || name.indexOf('\\') >= 0) {
                    throw new ZipException("its entry " + name + " is not inside " + folder + "/ (Zip Slip)");
                }
                long size = Math.max(0, entry.getSize());
                // The unpacking holds each entry to its own size, which it finds by the name. Android's ZipFile refuses a
                // name twice itself, as it opens the zip.
                if (sizes.put(name, size) != null) {
                    throw new ZipException("its entry " + name + " is in it twice");
                }
                // Each folder on its path once, also one that no entry lists: all its parts but the last, "" for a folder's own.
                Folder in = root;
                for (String part : path.subList(0, path.size() - 1)) {
                    Folder next = in.folders.get(part);
                    if (next == null) {
                        if (folders == MOST_MAP_ENTRIES) {
                            throw new ZipException("its names make more than " + MOST_MAP_ENTRIES + " folders, far more than a "
                                + "map has");
                        }
                        next = new Folder();
                        in.folders.put(part, next);
                        ++folders;
                        ++blocks;
                    }
                    in = next;
                }
                if (!entry.isDirectory()) {
                    blocks += size / BLOCK_BYTES + (size % BLOCK_BYTES == 0 ? 1 : 2);
                    scenario |= path.size() == 2 && isScenario(path.get(1));
                }
                // Checked at each entry, before a sum of sizes could pass what a long holds.
                if (blocks > MOST_ROOM / BLOCK_BYTES) {
                    throw new ZipException("its entries' sizes add up to more than any phone holds");
                }
            }
        } catch (IllegalArgumentException e) {
            throw notUtf8(e);
        }
        if (!scenario) {
            throw new Missing("its folder " + folder + "/ holds no scenario file");
        }
        return new MapZip(sizes, blocks * BLOCK_BYTES);
    }

    /**
     * {@code zip}'s central directory, where ZipFile finds it (centralDirectory), header by header from its start to its end,
     * as ZipFile reads it, but before ZipFile, which holds it whole: its entries' count. ZipException for a directory of more
     * than MOST_DIRECTORY_BYTES, for more than MOST_MAP_ENTRIES entries, for a name of more than MOST_NAME_BYTES or with a
     * file or folder name of more than MOST_PART_BYTES, for a name or a comment that is not UTF-8 (notUtf8), which Java 17's
     * ZipFile refuses and Android's takes with those bytes replaced, for an entry that is a link, which java.util.zip does
     * not show (its external attributes hold a Unix symbolic link's mode), and where the directory cannot be found or read.
     */
    private static int checkDirectory(File zip) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(zip, "r")) {
            long[] directory = centralDirectory(file);
            if (directory[1] - directory[0] > MOST_DIRECTORY_BYTES) {
                throw new ZipException("its central directory has more than " + MOST_DIRECTORY_BYTES + " bytes, far more than a "
                    + "map's");
            }
            file.seek(directory[0]);
            // The channel's position is the file's; closing the stream closes the file.
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(Channels.newInputStream(file.getChannel())))) {
                ByteBuffer header = ByteBuffer.allocate(CENTRAL_SIZE).order(ByteOrder.LITTLE_ENDIAN);
                CharsetDecoder utf8 = StandardCharsets.UTF_8.newDecoder();
                // By the directory's end, not by the count that the zip's end says, which ZipFile does not take either.
                int entries = 0;
                for (long at = directory[0]; at + CENTRAL_SIZE <= directory[1]; ++entries) {
                    if (entries == MOST_MAP_ENTRIES) {
                        throw new ZipException("it has more than " + MOST_MAP_ENTRIES + " entries, far more than a map has");
                    }
                    in.readFully(header.array());
                    if (header.getInt(0) != CENTRAL_SIGNATURE) {
                        throw new ZipException("its central directory has no header for its entry " + entries);
                    }
                    byte[] name = new byte[header.getShort(28) & 0xFFFF];
                    in.readFully(name);
                    if (name.length > MOST_NAME_BYTES) {
                        throw new ZipException("its entry " + head(name) + " has a name of more than " + MOST_NAME_BYTES + " bytes, "
                            + "far longer than a map's");
                    }
                    if (longestPart(name) > MOST_PART_BYTES) {
                        throw new ZipException("its entry " + head(name) + " has a file or folder name of more than "
                            + MOST_PART_BYTES + " bytes, more than a volume takes");
                    }
                    int comment = header.getShort(32) & 0xFFFF;
                    byte[] more = new byte[(header.getShort(30) & 0xFFFF) + comment];
                    in.readFully(more);
                    requireUtf8(utf8, name, 0, name.length);
                    requireUtf8(utf8, more, more.length - comment, comment);
                    boolean unix = (header.getShort(4) & 0xFFFF) >>> 8 == MADE_BY_UNIX;
                    if (unix && (header.getInt(38) >>> 16 & MODE_TYPE) == MODE_LINK) {
                        throw new ZipException("its entry " + new String(name, StandardCharsets.UTF_8) + " is a link (Zip Slip)");
                    }
                    at += CENTRAL_SIZE + name.length + more.length;
                }
                return entries;
            }
        } catch (EOFException e) {
            throw new ZipException("its central directory ends before its last entry");
        }
    }

    /** Refuses {@code count} bytes of {@code bytes} at {@code at} that are not UTF-8 (notUtf8). */
    private static void requireUtf8(CharsetDecoder utf8, byte[] bytes, int at, int count) throws ZipException {
        try {
            utf8.decode(ByteBuffer.wrap(bytes, at, count));
        } catch (CharacterCodingException e) {
            throw notUtf8(e);
        }
    }

    /** A name of more than 32 bytes, as a message shows it: its first 32. */
    private static String head(byte[] name) {
        return new String(name, 0, 32, StandardCharsets.UTF_8) + "...";
    }

    /** The bytes of the longest file or folder name in a zip entry's {@code name}, between its "/". */
    private static int longestPart(byte[] name) {
        int longest = 0;
        int part = 0;
        for (byte b : name) {
            part = b == '/' ? 0 : part + 1;
            longest = Math.max(longest, part);
        }
        return longest;
    }

    /**
     * Where {@code file}'s central directory begins and ends, as ZipFile finds it: right before the zip's last end, whose
     * comment runs to the zip's last byte, or right before ZIP64's end, where a locator right before the end leads to one
     * that agrees with the end, as Java 17's ZipFile takes it. ZipException where a ZipFile could find another: past a last
     * end whose comment does not run to the zip's last byte, ZipFile goes on to an earlier one, unless it finds headers where
     * the last one says; and Java 8's ZipFile, on which older Androids' is built, takes ZIP64's end where the end leaves it a
     * value alone, and then whatever its locator leads to.
     */
    private static long[] centralDirectory(RandomAccessFile file) throws IOException {
        long length = file.length();
        int tail = (int) Math.min(length, END_SIZE + 0xFFFF);
        ByteBuffer end = read(file, length - tail, tail);
        int at = tail - END_SIZE;
        while (at >= 0 && end.getInt(at) != END_SIGNATURE) {
            --at;
        }
        if (at < 0) {
            throw new ZipException("it has no end of its central directory");
        }
        if (at + END_SIZE + (end.getShort(at + 20) & 0xFFFF) != tail) {
            throw new ZipException("its end's comment does not run to its last byte");
        }
        long position = length - tail + at;
        int count = end.getShort(at + 10) & 0xFFFF;
        long size = end.getInt(at + 12) & 0xFFFFFFFFL;
        long offset = end.getInt(at + 16) & 0xFFFFFFFFL;
        boolean leftToZip64 = count == 0xFFFF || size == 0xFFFFFFFFL || offset == 0xFFFFFFFFL;
        ByteBuffer locator = read(file, position - ZIP64_LOCATOR_SIZE, ZIP64_LOCATOR_SIZE);
        boolean located = locator != null && locator.getInt(0) == ZIP64_LOCATOR_SIGNATURE;
        long zip64At = located ? locator.getLong(8) : -1;
        ByteBuffer zip64 = located ? read(file, zip64At, ZIP64_END_SIZE) : null;
        if (zip64 == null || zip64.getInt(0) != ZIP64_END_SIGNATURE) {
            if (leftToZip64) {
                throw new ZipException(located ? "its ZIP64 end is not where its locator says" : "its ZIP64 end has no locator");
            }
        } else if ((zip64.getLong(32) == count || count == 0xFFFF) && (zip64.getLong(40) == size || size == 0xFFFFFFFFL)
                && (zip64.getLong(48) == offset || offset == 0xFFFFFFFFL)) {
            // Where the end leaves ZIP64's end no value, Java 8's ZipFile reads the directory right before the end.
            ByteBuffer before = leftToZip64 ? null : read(file, position - size, 4);
            if (before != null && before.getInt(0) == CENTRAL_SIGNATURE) {
                throw new ZipException("it has a central directory before its ZIP64 end and another before its end");
            }
            position = zip64At;
            size = zip64.getLong(40);
        } else if (leftToZip64) {
            throw new ZipException("its end and its ZIP64 end do not agree");
        }
        if (size < 0 || size > position) {
            throw new ZipException("its central directory does not fit in it");
        }
        return new long[] {position - size, position};
    }

    /** {@code file}'s {@code count} bytes at {@code at}, little-endian; null where they are not all in it. */
    private static ByteBuffer read(RandomAccessFile file, long at, int count) throws IOException {
        if (at < 0 || at > file.length() - count) {
            return null;
        }
        ByteBuffer bytes = ByteBuffer.allocate(count).order(ByteOrder.LITTLE_ENDIAN);
        file.seek(at);
        file.readFully(bytes.array());
        return bytes;
    }

    private static void collectMapFolders(File dir, List<File> out) {
        if (hasScenario(dir)) {
            out.add(dir);
        }
        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory()) {
                    collectMapFolders(child, out);
                }
            }
        }
    }

    private static File findModInfo(File dir) {
        if (new File(dir, "mod_info.lua").isFile()) {
            return dir;
        }
        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory()) {
                    File found = findModInfo(child);
                    if (found != null) {
                        return found;
                    }
                }
            }
        }
        return null;
    }

    /**
     * {@code zip}'s files into {@code dest}, none outside it and its names UTF-8 (ZipException). {@code sizes}: for a map zip
     * that the commit's checks passed (checkMapZip), its entries' bytes by their exact names, which it unpacks, all of them
     * and no others, each once and to no more than its bytes, as the claim of the room counted them (ZipException); null for
     * any entry of any size, as the game's own downloads unpack FAF's files. {@code stop}: what stops it.
     */
    static void unzip(File zip, File dest, Map<String, Long> sizes, Cancellation.Check stop) throws IOException {
        String root = dest.getCanonicalPath() + File.separator;
        byte[] buffer = new byte[1 << 16];
        Set<String> unpacked = new HashSet<>();
        try (ZipInputStream in = new ZipInputStream(new FileInputStream(zip))) {
            ZipEntry entry;
            while ((entry = next(in)) != null) {
                String name = entry.getName();
                long most = Long.MAX_VALUE;
                if (sizes != null) {
                    // The name in the entry's own header: the checks saw the directory's.
                    Long size = sizes.get(name);
                    if (size == null) {
                        throw new ZipException("its entry " + name + " is not in its central directory");
                    }
                    if (!unpacked.add(name)) {
                        throw new ZipException("its entry " + name + " comes twice");
                    }
                    most = size;
                }
                File target = new File(dest, name);
                if (!target.getCanonicalPath().startsWith(root)) {
                    throw new ZipException("zip entry outside its folder: " + name);
                }
                if (entry.isDirectory()) {
                    Storage.mkdirs(target);
                    continue;
                }
                Storage.mkdirs(target.getParentFile());
                long left = most;
                try (OutputStream out = new FileOutputStream(target)) {
                    int read;
                    while ((read = in.read(buffer)) > 0) {
                        // ZipInputStream holds an entry's data to its sizes only once it has read it whole, and to a data
                        // descriptor's, which need not be the size that the claim counted.
                        if (read > left) {
                            throw new ZipException("its entry " + name + " unpacks to more than its " + most + " bytes");
                        }
                        left -= read;
                        out.write(buffer, 0, read);
                        // A big map unpacks for seconds after its download's last byte.
                        stop.check();
                    }
                }
            }
        }
        // ZipInputStream takes an own header that it cannot read, as a damaged download leaves it, for the entries' end.
        if (sizes != null) {
            for (String name : sizes.keySet()) {
                if (!unpacked.contains(name)) {
                    throw new ZipException("its entries' own headers end before its entry " + name);
                }
            }
        }
    }

    /** The zip's next entry, or null after its last, read from its own header. */
    private static ZipEntry next(ZipInputStream in) throws IOException {
        try {
            return in.getNextEntry();
        } catch (IllegalArgumentException e) {
            throw notUtf8(e);
        }
    }

    /**
     * java.util.zip's IllegalArgumentException as the ZipException it is: an entry's name, or in ZipFile its comment, that is
     * not UTF-8, as older tools on Windows write them in their code page without ZIP's UTF-8 flag, which java.util.zip reads
     * as UTF-8 all the same (ScfaZip.next).
     */
    private static ZipException notUtf8(Exception cause) {
        ZipException e = new ZipException("an entry's name or comment is not UTF-8, as older tools on Windows write them");
        e.initCause(cause);
        return e;
    }

    /** A copy of the folder {@code source} as {@code dest} (shared storage has no links). */
    static void copyTree(File source, File dest) throws IOException {
        if (source.isDirectory()) {
            Storage.mkdirs(dest);
            File[] children = source.listFiles();
            if (children != null) {
                for (File child : children) {
                    copyTree(child, new File(dest, child.getName()));
                }
            }
            return;
        }
        byte[] buffer = new byte[1 << 16];
        try (InputStream in = new FileInputStream(source); OutputStream out = new FileOutputStream(dest)) {
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        }
    }
}
