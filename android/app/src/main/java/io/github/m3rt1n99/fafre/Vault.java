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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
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
 * brings (Inbox) unpacks so too, beside its part in the inbox, once the commit's checks passed (checkMapZip).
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
    /** ZIP64's end of the central directory, and its locator right before the zip's own end. */
    private static final int ZIP64_END_SIGNATURE = 0x06064b50;
    private static final int ZIP64_LOCATOR_SIGNATURE = 0x07064b50;
    private static final int ZIP64_LOCATOR_SIZE = 20;
    /** An entry's header in the central directory, and its size without its name, extra field and comment. */
    private static final int CENTRAL_SIGNATURE = 0x02014b50;
    private static final int CENTRAL_SIZE = 46;
    /** "Version made by"'s system of an entry whose external attributes hold a Unix mode, and that mode's type of a link. */
    private static final int MADE_BY_UNIX = 3;
    private static final int MODE_TYPE = 0xF000;
    private static final int MODE_LINK = 0xA000;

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
            return extractMap(zip, maps, folder, Long.MAX_VALUE, Cancellation::check);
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
            unzip(zip, raw, Long.MAX_VALUE, Cancellation::check);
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
            unzip(zip, raw, Long.MAX_VALUE, Cancellation::check);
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
     * {@code most}: the bytes its files may unpack to (unzip); {@code stop}: what stops the unpacking.
     */
    static File extractMap(File zip, File mapsDir, String folder, long most, Cancellation.Check stop) throws IOException {
        File raw = unpacked(zip);
        try {
            Storage.deleteTree(raw);
            unzip(zip, raw, most, stop);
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

    /**
     * A map zip that the FAF client brings (Inbox's commit), checked before it unpacks: it opens as a zip, its names and
     * comments UTF-8 (notUtf8), each of its entries lies inside {@code <folder>/}, in any case, with no absolute path, no
     * "..", no "\" and no link (ZipException: a Zip Slip is a corrupt file), and the folder holds its scenario (Missing). Its
     * bytes unpacked, as its directory says them: what its unpacking may write (unzip).
     */
    static long checkMapZip(File zip, String folder) throws IOException {
        long unpacked = 0;
        boolean scenario = false;
        // ZipFile decodes the names and the comments as it opens or as it lists them, by its version.
        try (ZipFile file = new ZipFile(zip)) {
            for (Enumeration<? extends ZipEntry> entries = file.entries(); entries.hasMoreElements(); ) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                List<String> path = Arrays.asList(name.split("/", -1));
                if (path.size() < 2 || !path.get(0).equalsIgnoreCase(folder) || path.contains("..") || name.indexOf('\\') >= 0) {
                    throw new ZipException("its entry " + name + " is not inside " + folder + "/ (Zip Slip)");
                }
                scenario |= path.size() == 2 && !entry.isDirectory() && isScenario(path.get(1));
                unpacked += Math.max(0, entry.getSize());
            }
        } catch (IllegalArgumentException e) {
            throw notUtf8(e);
        }
        String link = link(zip);
        if (link != null) {
            throw new ZipException("its entry " + link + " is a link (Zip Slip)");
        }
        if (!scenario) {
            throw new Missing("its folder " + folder + "/ holds no scenario file");
        }
        return unpacked;
    }

    /**
     * The name of the first entry that {@code zip}'s central directory has as a link, or null: java.util.zip shows no
     * entry's external attributes, where a Unix symbolic link's mode is. ZipException where the directory cannot be read.
     */
    private static String link(File zip) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(zip, "r")) {
            long[] directory = centralDirectory(file);
            file.seek(directory[0]);
            // The channel's position is the file's; closing the stream closes the file.
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(Channels.newInputStream(file.getChannel())))) {
                ByteBuffer header = ByteBuffer.allocate(CENTRAL_SIZE).order(ByteOrder.LITTLE_ENDIAN);
                for (long i = 0; i < directory[1]; ++i) {
                    in.readFully(header.array());
                    if (header.getInt(0) != CENTRAL_SIGNATURE) {
                        throw new ZipException("its central directory has no header for its entry " + i);
                    }
                    byte[] name = new byte[header.getShort(28) & 0xFFFF];
                    in.readFully(name);
                    in.readFully(new byte[(header.getShort(30) & 0xFFFF) + (header.getShort(32) & 0xFFFF)]);
                    boolean unix = (header.getShort(4) & 0xFFFF) >>> 8 == MADE_BY_UNIX;
                    if (unix && (header.getInt(38) >>> 16 & MODE_TYPE) == MODE_LINK) {
                        return new String(name, StandardCharsets.UTF_8);
                    }
                }
                return null;
            }
        } catch (EOFException e) {
            throw new ZipException("its central directory ends before its last entry");
        }
    }

    /**
     * Where {@code file}'s central directory begins, and its entries' count: by its end, or ZIP64's end where that says so,
     * the directory right before it, as ZipFile reads it.
     */
    private static long[] centralDirectory(RandomAccessFile file) throws IOException {
        long length = file.length();
        int tail = (int) Math.min(length, END_SIZE + 0xFFFF);
        ByteBuffer end = ByteBuffer.allocate(tail).order(ByteOrder.LITTLE_ENDIAN);
        file.seek(length - tail);
        file.readFully(end.array());
        for (int at = tail - END_SIZE; at >= 0; --at) {
            // The end's comment runs to the zip's last byte.
            if (end.getInt(at) != END_SIGNATURE || at + END_SIZE + (end.getShort(at + 20) & 0xFFFF) != tail) {
                continue;
            }
            long position = length - tail + at;
            long entries = end.getShort(at + 10) & 0xFFFF;
            long size = end.getInt(at + 12) & 0xFFFFFFFFL;
            if (entries == 0xFFFF || size == 0xFFFFFFFFL || end.getInt(at + 16) == -1) {
                int locator = at - ZIP64_LOCATOR_SIZE;
                if (locator < 0 || end.getInt(locator) != ZIP64_LOCATOR_SIGNATURE) {
                    throw new ZipException("its ZIP64 end has no locator");
                }
                position = end.getLong(locator + 8);
                ByteBuffer zip64 = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN);
                file.seek(position);
                file.readFully(zip64.array());
                if (zip64.getInt(0) != ZIP64_END_SIGNATURE) {
                    throw new ZipException("its ZIP64 end is not where its locator says");
                }
                entries = zip64.getLong(32);
                size = zip64.getLong(40);
            }
            if (entries < 0 || size < 0 || size > position) {
                throw new ZipException("its central directory does not fit in it");
            }
            return new long[] {position - size, entries};
        }
        throw new ZipException("it has no end of its central directory");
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
     * {@code zip}'s files into {@code dest}, none outside it, its names UTF-8 and no more than {@code most} bytes of them, as
     * a claim of the room counted them (ZipException); {@code stop}: what stops it.
     */
    static void unzip(File zip, File dest, long most, Cancellation.Check stop) throws IOException {
        String root = dest.getCanonicalPath() + File.separator;
        byte[] buffer = new byte[1 << 16];
        long left = most;
        try (ZipInputStream in = new ZipInputStream(new FileInputStream(zip))) {
            ZipEntry entry;
            while ((entry = next(in)) != null) {
                File target = new File(dest, entry.getName());
                if (!target.getCanonicalPath().startsWith(root)) {
                    throw new ZipException("zip entry outside its folder: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Storage.mkdirs(target);
                    continue;
                }
                Storage.mkdirs(target.getParentFile());
                try (OutputStream out = new FileOutputStream(target)) {
                    int read;
                    while ((read = in.read(buffer)) > 0) {
                        // ZipInputStream holds an entry's data to its sizes only once it has read it whole, and to a data
                        // descriptor's, which need not be the sizes that the claim counted.
                        if (read > left) {
                            throw new ZipException("it unpacks to more than " + most + " bytes");
                        }
                        left -= read;
                        out.write(buffer, 0, read);
                        // A big map unpacks for seconds after its download's last byte.
                        stop.check();
                    }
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
    private static ZipException notUtf8(IllegalArgumentException cause) {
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
