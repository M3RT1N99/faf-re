package io.github.m3rt1n99.fafre;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The map and the mods a launcher's start names, into the game's vault (Preparation): from FAF's servers when the phone has
 * not got them, checked against the name and the uid asked for, and each failure as the start's code. Also M28AI, into the
 * replay test's cache.
 */
public class VaultTest {
    private static final String UID = "e7846e9b-23a4-4b95-ae3a-fb69b289a585";
    private static final GameFiles.Log LOG = new GameFiles.Log() {
        @Override
        public void line(String text) {
        }

        @Override
        public void step(String text) {
        }
    };

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    @After
    public void noCancelLeft() {
        Cancellation.reset();
    }

    /** FAF's content server as the fetches download from it: each URL's zip, of these entries; others are not there. */
    private static final class Server implements Http.Downloads {
        final Map<String, Map<String, String>> zips = new LinkedHashMap<>();
        final List<String> downloaded = new ArrayList<>();
        /** The user's Back right after a download's last byte, which the download's own loop no longer sees. */
        boolean backAfterLastByte;

        @Override
        public byte[] bytes(String url) {
            throw new AssertionError(url);
        }

        @Override
        public void download(String url, File dest, Http.Progress progress) throws IOException {
            Map<String, String> entries = zips.get(url);
            if (entries == null) {
                throw new Http.StatusException(url, 404);
            }
            downloaded.add(url);
            try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(dest))) {
                for (Map.Entry<String, String> entry : entries.entrySet()) {
                    zip.putNextEntry(new ZipEntry(entry.getKey()));
                    zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                    zip.closeEntry();
                }
            }
            if (backAfterLastByte) {
                Cancellation.request();
            }
        }
    }

    private static Map<String, String> entries(String... nameText) {
        Map<String, String> entries = new LinkedHashMap<>();
        for (int i = 0; i < nameText.length; i += 2) {
            entries.put(nameText[i], nameText[i + 1]);
        }
        return entries;
    }

    private static String modInfo(String uid) {
        return "name = \"M28AI\"\nversion = 247\n  uid = '" + uid + "'\ndescription = \"an AI\"\n";
    }

    @Test
    public void aMapComesFromFafsVaultIntoTheGamesOnceAndNotWhenSomeoneHasIt() throws IOException {
        Storage storage = new Storage(folder.getRoot());
        File maps = new File(folder.getRoot(), "game/vault/maps");
        Server server = new Server();
        server.zips.put(Http.MAP_URL + "scmp_007.zip", entries("SCMP_007/SCMP_007_scenario.lua", "version = 3",
            "SCMP_007/SCMP_007.scmap", "x"));

        File map = Vault.fetchMap(storage, Storage.mkdirs(maps), "scmp_007", LOG, server, null);

        assertEquals(new File(maps, "scmp_007"), map);
        assertTrue(new File(map, "SCMP_007_scenario.lua").isFile());
        assertEquals(map, Vault.fetchMap(storage, maps, "scmp_007", LOG, server, null));
        assertEquals("downloaded once, and the zip is gone", 1, server.downloaded.size());
        assertFalse(new File(storage.parity, "downloads/scmp_007.zip").exists());
        // The user's SCFA has its own maps, which every init file mounts.
        Storage.mkdirs(new File(storage.scfa, "maps/X1MP_005"));
        GameFiles.write(new File(storage.scfa, "maps/X1MP_005/X1MP_005_scenario.lua"), "version = 3");
        assertTrue(Vault.inScfa(storage, "x1mp_005"));
        assertFalse(Vault.inScfa(storage, "scmp_007"));
    }

    @Test
    public void aMapFafHasNotIsNoMapAndANetworkFailureADownloadsFailure() {
        Storage storage = new Storage(folder.getRoot());
        File maps = Storage.mkdirs(new File(folder.getRoot(), "game/vault/maps"));
        Server server = new Server();
        server.zips.put(Http.MAP_URL + "empty.v0001.zip", entries("readme.txt", "no map"));

        IOException missing = assertThrows(IOException.class, () -> Vault.fetchMap(storage, maps, "nothing.v0001", LOG, server, null));
        assertEquals(GameStart.Code.NO_MAP, GameStart.fetchFailure(missing, GameStart.Code.NO_MAP, "the map nothing.v0001").code);
        IOException empty = assertThrows(IOException.class, () -> Vault.fetchMap(storage, maps, "empty.v0001", LOG, server, null));
        GameStart.Failure noMap = GameStart.fetchFailure(empty, GameStart.Code.NO_MAP, "the map empty.v0001");
        assertEquals(GameStart.Code.NO_MAP, noMap.code);
        assertEquals("the map empty.v0001: no one map folder empty.v0001 in the map zip (0 with a scenario file)", noMap.getMessage());
        assertEquals("nothing left behind", Collections.emptyList(), Arrays.asList(maps.list()));
    }

    @Test
    public void aGeneratedMapThePhoneHasNotIsNoMapBeforeAnyRequest() throws IOException {
        Storage storage = new Storage(folder.getRoot());
        File maps = Storage.mkdirs(new File(folder.getRoot(), "game/vault/maps"));
        String generated = "neroxis_map_generator_1.12.3_mzqw4ykjmfuwe_aiea";
        Http.Downloads noRequest = new Http.Downloads() {
            @Override
            public byte[] bytes(String url) {
                throw new AssertionError("a request for " + url);
            }

            @Override
            public void download(String url, File dest, Http.Progress progress) {
                throw new AssertionError("a request for " + url);
            }
        };

        IOException missing = assertThrows(IOException.class, () -> Vault.fetchMap(storage, maps, generated, LOG, noRequest, null));

        GameStart.Failure noMap = GameStart.fetchFailure(missing, GameStart.Code.NO_MAP, "the map " + generated);
        assertEquals(GameStart.Code.NO_MAP, noMap.code);
        assertEquals("the map " + generated + ": generated maps cannot be played on the phone yet: FAF's map generator makes "
            + "each on the computer that plays it, and FAF's map vault has none", noMap.getMessage());
        // One that the phone has, which someone put into the vault, plays.
        File have = Storage.mkdirs(new File(maps, generated));
        GameFiles.write(new File(have, generated + "_scenario.lua"), "version = 3");
        assertEquals(have, Vault.fetchMap(storage, maps, generated, LOG, noRequest, null));
        assertTrue(Vault.generatedMap("NEROXIS_MAP_GENERATOR_1.8.5_abc"));
        assertFalse("the vault's", Vault.generatedMap("neroxis_valley.v0002"));
        assertFalse(Vault.generatedMap("scmp_007"));
    }

    @Test
    public void aFetchsFailureHasTheStartsCode() {
        assertEquals(GameStart.Code.NO_MOD, GameStart.fetchFailure(new Http.StatusException("u", 404), GameStart.Code.NO_MOD, "m").code);
        assertEquals(GameStart.Code.NO_MAP, GameStart.fetchFailure(new Http.StatusException("u", 403), GameStart.Code.NO_MAP, "m").code);
        assertEquals(GameStart.Code.NO_MAP, GameStart.fetchFailure(new Vault.Missing("x"), GameStart.Code.NO_MAP, "m").code);
        for (IOException network : new IOException[] {new Http.StatusException("u", 500), new IOException("Connection reset"),
            new Http.StorageException("the phone cannot write x.part (ENOSPC)")}) {
            GameStart.Failure failure = GameStart.fetchFailure(network, GameStart.Code.NO_MAP, "the map x");
            assertEquals(GameStart.Code.DOWNLOAD, failure.code);
            assertEquals("the map x: " + network.getMessage(), failure.getMessage());
        }
        GameStart.Failure cancelled = GameStart.fetchFailure(new Cancellation.Cancelled(), GameStart.Code.NO_MAP, "the map x");
        assertEquals(GameStart.Code.CANCELLED, cancelled.code);
        assertEquals("Back ended the start while it fetched what the game needs", cancelled.getMessage());
    }

    @Test
    public void aModComesAsItsZipsFolderInPlaceOfAnOlderVersion() throws IOException {
        Storage storage = new Storage(folder.getRoot());
        File mods = Storage.mkdirs(new File(folder.getRoot(), "game/vault/mods"));
        // The older version, in the folder the new one's zip has.
        Storage.mkdirs(new File(mods, "M28AI"));
        GameFiles.write(new File(mods, "M28AI/mod_info.lua"), modInfo("an-older-uid"));
        GameFiles.write(new File(mods, "M28AI/old.lua"), "x");
        Server server = new Server();
        server.zips.put(Http.MOD_URL + "m28ai.v0247.zip", entries("M28AI/mod_info.lua", modInfo(UID), "M28AI/lua/ai.lua", "x"));

        File mod = Vault.fetchMod(storage, mods, UID, "m28ai.v0247.zip", LOG, server, null);

        assertEquals(new File(mods, "M28AI"), mod);
        assertTrue(new File(mod, "lua/ai.lua").isFile());
        assertFalse("the older version is gone", new File(mod, "old.lua").exists());
        assertEquals(UID, Vault.modUid(new File(mod, "mod_info.lua")));
        assertEquals(Collections.singletonList("M28AI"), Arrays.asList(mods.list()));
        // The older version left the vault whole and went beside the zip, which is gone too.
        assertEquals("nothing in downloads", Collections.emptyList(), Arrays.asList(storage.downloads().list()));
        // There now, in any case: no download, and no file needed.
        assertEquals(mod, Vault.fetchMod(storage, mods, UID.toUpperCase(java.util.Locale.ROOT), null, LOG, server, null));
        assertEquals(1, server.downloaded.size());
    }

    @Test
    public void aModsFileMustHoldItsUid() {
        Storage storage = new Storage(folder.getRoot());
        File mods = Storage.mkdirs(new File(folder.getRoot(), "game/vault/mods"));
        Server server = new Server();
        server.zips.put(Http.MOD_URL + "other.v0001.zip", entries("Other/mod_info.lua", modInfo("12345678-aaaa")));
        server.zips.put(Http.MOD_URL + "none.v0001.zip", entries("Other/readme.txt", "x"));

        Vault.Missing other = assertThrows(Vault.Missing.class,
            () -> Vault.fetchMod(storage, mods, UID, "other.v0001.zip", LOG, server, null));
        assertEquals("other.v0001.zip holds the mod 12345678-aaaa, not " + UID, other.getMessage());
        Vault.Missing none = assertThrows(Vault.Missing.class,
            () -> Vault.fetchMod(storage, mods, UID, "none.v0001.zip", LOG, server, null));
        assertEquals("none.v0001.zip holds no mod_info.lua", none.getMessage());
        Vault.Missing unnamed = assertThrows(Vault.Missing.class, () -> Vault.fetchMod(storage, mods, UID, null, LOG, server, null));
        assertEquals("the phone has no mod " + UID + ", and the start names no file of it", unnamed.getMessage());
        IOException notThere = assertThrows(IOException.class,
            () -> Vault.fetchMod(storage, mods, UID, "gone.v0001.zip", LOG, server, null));
        assertEquals(GameStart.Code.NO_MOD, GameStart.fetchFailure(notThere, GameStart.Code.NO_MOD, "the mod " + UID).code);
        assertEquals("nothing left behind", Collections.emptyList(), Arrays.asList(mods.list()));
    }

    @Test
    public void aModWhoseZipHasNoFolderGetsItsUidAsOne() throws IOException {
        Storage storage = new Storage(folder.getRoot());
        File mods = Storage.mkdirs(new File(folder.getRoot(), "game/vault/mods"));
        Server server = new Server();
        server.zips.put(Http.MOD_URL + "flat.v0001.zip", entries("mod_info.lua", modInfo(UID)));

        assertEquals(new File(mods, UID), Vault.fetchMod(storage, mods, UID, "flat.v0001.zip", LOG, server, null));
    }

    @Test
    public void backAfterADownloadsLastByteStopsItsUnpackingAndLeavesNothing() {
        Storage storage = new Storage(folder.getRoot());
        File maps = Storage.mkdirs(new File(folder.getRoot(), "game/vault/maps"));
        File mods = Storage.mkdirs(new File(folder.getRoot(), "game/vault/mods"));
        Server server = new Server();
        server.zips.put(Http.MAP_URL + "scmp_007.zip", entries("SCMP_007/SCMP_007_scenario.lua", "version = 3"));
        server.zips.put(Http.MOD_URL + "m28ai.v0247.zip", entries("M28AI/mod_info.lua", modInfo(UID)));
        server.backAfterLastByte = true;

        assertThrows(Cancellation.Cancelled.class, () -> Vault.fetchMap(storage, maps, "scmp_007", LOG, server, null));
        assertThrows(Cancellation.Cancelled.class,
            () -> Vault.fetchMod(storage, mods, UID, "m28ai.v0247.zip", LOG, server, null));

        assertEquals(2, server.downloaded.size());
        assertEquals("nothing in the vault", Collections.emptyList(), Arrays.asList(maps.list()));
        assertEquals("nothing in the vault", Collections.emptyList(), Arrays.asList(mods.list()));
        assertEquals("nothing in downloads", Collections.emptyList(), Arrays.asList(storage.downloads().list()));
    }

    @Test
    public void aZipUnpacksBesideItOutOfTheVaultWhereAHalfUnpackedOneIsNoMod() throws IOException {
        Storage storage = new Storage(folder.getRoot());
        File mods = Storage.mkdirs(new File(folder.getRoot(), "game/vault/mods"));
        File zip = new File(storage.downloads(), UID + ".zip");
        File unpacked = Vault.unpacked(zip);
        assertEquals(storage.downloads(), unpacked.getParentFile());
        // What a process that ended while the zip unpacked left: its mod_info.lua, and not the rest.
        GameFiles.write(new File(Storage.mkdirs(new File(unpacked, "M28AI")), "mod_info.lua"), modInfo(UID));
        assertNull(Vault.modWithUid(mods, UID));
        Server server = new Server();
        server.zips.put(Http.MOD_URL + "m28ai.v0247.zip", entries("M28AI/mod_info.lua", modInfo(UID), "M28AI/lua/ai.lua", "x"));

        File mod = Vault.fetchMod(storage, mods, UID, "m28ai.v0247.zip", LOG, server, null);

        assertEquals(new File(mods, "M28AI"), mod);
        assertTrue("whole", new File(mod, "lua/ai.lua").isFile());
        assertFalse(unpacked.exists());
        assertFalse(zip.exists());
    }

    @Test
    public void aCancelWhileM28AIUnpacksLeavesNoneTheReplayTestsNextRunTakes() throws IOException {
        // The replay test's cache takes any folder with a mod_info.lua for whole, and its Cancel stops an unpack: one right
        // after the download leaves nothing there, and the next run fetches M28AI again.
        Storage storage = new Storage(folder.getRoot());
        Server server = new Server();
        server.zips.put(Http.MOD_URL + "m28ai.v0247.zip", entries("M28AI/mod_info.lua", modInfo(UID), "M28AI/lua/ai.lua", "x"));
        server.backAfterLastByte = true;
        assertThrows(Cancellation.Cancelled.class, () -> Vault.m28(storage, 247, LOG, server));
        assertEquals("nothing in the cache", Collections.emptyList(), Arrays.asList(storage.m28().list()));

        Cancellation.reset();
        server.backAfterLastByte = false;
        File mod = Vault.m28(storage, 247, LOG, server);

        assertEquals(new File(storage.m28(), "m28ai.v0247/M28AI"), mod);
        assertTrue("whole", new File(mod, "lua/ai.lua").isFile());
        assertEquals(2, server.downloaded.size());
        assertEquals("nothing in downloads", Collections.emptyList(), Arrays.asList(storage.downloads().list()));
    }

    @Test
    public void aModInfoWithoutAUidHasNone() throws IOException {
        File info = new File(folder.getRoot(), "mod_info.lua");
        GameFiles.write(info, "name = \"x\"\nversion = 1\n");
        assertNull(Vault.modUid(info));
        GameFiles.write(info, "uid=\"a1b2c3d4\"");
        assertEquals("a1b2c3d4", Vault.modUid(info));
    }

    /**
     * A client's map zip's link is found in ZIP64's central directory too, which some writers write for any zip: java.util.zip
     * shows no entry's mode, so the check reads the directory itself.
     */
    @Test
    public void aLinkIsFoundInAZip64sCentralDirectoryToo() throws IOException {
        byte[] zip64 = asZip64(zip("many/many_scenario.lua", "version = 3", "many/lua", "/etc"), true);
        File plain = write("many.zip", zip64);
        File link = write("link.zip", asLink(zip64, "many/lua"));

        Vault.checkMapZip(plain, "many");
        ZipException found = assertThrows(ZipException.class, () -> Vault.checkMapZip(link, "many"));
        assertEquals("its entry many/lua is a link (Zip Slip)", found.getMessage());
    }

    /**
     * An unpacking of a checked map zip writes no more than each entry's bytes in its directory, as a claim of the room
     * counted them, whatever its data inflate to: ZipInputStream holds an entry's data to its sizes only once it has read it
     * whole, and to a data descriptor's, which a zip bomb's central directory need not repeat. The game's own downloads
     * unpack any entry whole.
     */
    @Test
    public void anUnpackingWritesNoMoreThanItMay() throws IOException {
        String scmap = "map/map.scmap";
        File zip = write("map.zip", withSize(zip("map/map_scenario.lua", "version = 3", scmap, "x".repeat(1 << 20)), scmap, 1000));
        File dest = new File(folder.getRoot(), "unpacked");

        ZipException more = assertThrows(ZipException.class,
            () -> Vault.unzip(zip, dest, Vault.checkMapZip(zip, "map").sizes, Cancellation.NONE));

        assertEquals("its entry map/map.scmap unpacks to more than its 1000 bytes", more.getMessage());
        long written;
        try (Stream<Path> files = Files.walk(dest.toPath())) {
            written = files.filter(Files::isRegularFile).mapToLong(file -> file.toFile().length()).sum();
        }
        assertTrue(written + " bytes written", written <= 1011);
        File whole = new File(folder.getRoot(), "whole");
        Vault.unzip(zip, whole, null, Cancellation.NONE);
        assertEquals("whole", 1 << 20, new File(whole, scmap).length());
    }

    /**
     * A map zip has 10,000 entries at most, far more than a map has: each takes a block at least where it unpacks, and time
     * under its entry's lock.
     */
    @Test
    public void aMapZipHas10000EntriesAtMost() throws IOException {
        File atMost = write("at-most.zip", zip(map("many", 10_000)));
        File more = write("more.zip", zip(map("many", 10_001)));

        Vault.checkMapZip(atMost, "many");
        assertEquals("it has more than 10000 entries, far more than a map has",
            assertThrows(ZipException.class, () -> Vault.checkMapZip(more, "many")).getMessage());
    }

    /** A map zip's entries are counted in its central directory, as ZipFile lists them, not by the count that its end says. */
    @Test
    public void aMapZipsEntriesAreCountedInItsDirectoryNotByItsEnd() throws IOException {
        File more = write("more.zip", withEndCount(zip(map("many", 10_001)), 1));

        assertEquals("it has more than 10000 entries, far more than a map has",
            assertThrows(ZipException.class, () -> Vault.checkMapZip(more, "many")).getMessage());
    }

    /** A map zip's names make 10,000 folders at most, also where it lists none of them: each takes a block where it unpacks. */
    @Test
    public void aMapZipsNamesMake10000FoldersAtMost() throws IOException {
        // The folder many and 9,999 in it, of a file each, the most entries; then a folder more in one of them.
        String[] nameText = map("many", 10_000);
        for (int i = 1; i < 10_000; ++i) {
            nameText[2 * i] = "many/" + i + "/x";
        }
        File atMost = write("at-most.zip", zip(nameText));
        nameText[2] = "many/1/more/x";
        File more = write("more.zip", zip(nameText));

        Vault.checkMapZip(atMost, "many");
        assertEquals("its names make more than 10000 folders, far more than a map has",
            assertThrows(ZipException.class, () -> Vault.checkMapZip(more, "many")).getMessage());
    }

    /**
     * A map zip whose last end's comment does not run to its last byte is CORRUPT: ZipFile then takes that end where it finds
     * headers where the end says, as some tools leave bytes after a zip's end, or goes on to an earlier one. Another end, of
     * an empty directory, in its last entry's comment, whose own comment ran to the zip's last byte, one more than the zip's
     * own end, hid the zip's entries and their links from the checks, while ZipFile listed them and they unpacked.
     */
    @Test
    public void aMapZipWhoseLastEndsCommentDoesNotRunToItsLastByteIsCorrupt() throws IOException {
        byte[] plain = zip("many/many_scenario.lua", "version = 3", "many/lua", "/etc");
        File link = write("link.zip", withEndInComment(asLink(plain, "many/lua"), "many/lua"));
        File more = write("more.zip", withEndInComment(zip(map("many", 10_001)), "many/e/10000"));

        try (ZipFile all = new ZipFile(more)) {
            assertEquals(10_001, all.size());
        }
        for (File zip : new File[] {link, more}) {
            assertEquals(zip.getName(), "its end's comment does not run to its last byte",
                assertThrows(ZipException.class, () -> Vault.checkMapZip(zip, "many")).getMessage());
        }
    }

    /**
     * A map zip whose end leaves its count to ZIP64's end, and whose ZIP64 end says another directory than its end, is
     * CORRUPT: Java 17's ZipFile reads the directory that its end says, Java 8's the ZIP64 end's. A ZIP64 end of an empty
     * directory in its last entry's extra field hid its entries and their links from the checks.
     */
    @Test
    public void aMapZipWhoseEndAndZip64EndDoNotAgreeIsCorrupt() throws IOException {
        byte[] plain = zip("many/many_scenario.lua", "version = 3", "many/lua", "/etc");
        File link = write("link.zip", withZip64EndInExtra(asLink(plain, "many/lua"), "many/lua"));
        File more = write("more.zip", withZip64EndInExtra(zip(map("many", 10_001)), "many/e/10000"));

        for (File zip : new File[] {link, more}) {
            assertEquals(zip.getName(), "its end and its ZIP64 end do not agree",
                assertThrows(ZipException.class, () -> Vault.checkMapZip(zip, "many")).getMessage());
        }
    }

    /**
     * A ZIP64 end that the zip's end does not call for, whose values its end keeps, as Info-ZIP's zip writes a zip that it
     * streams, is read as ZipFile reads it: the directory right before the ZIP64 end. A zip that also has a directory's
     * header right where its end's size says, where Java 8's ZipFile, on which older Androids' is built, reads it, is
     * CORRUPT.
     */
    @Test
    public void aZip64EndThatTheEndDoesNotCallForIsReadAsZipFileReadsIt() throws IOException {
        byte[] plain = zip("many/many_scenario.lua", "version = 3", "many/lua", "/etc");
        File zip64 = write("zip64.zip", asZip64(plain, false));
        File link = write("link.zip", asZip64(asLink(plain, "many/lua"), false));
        // Its first entry's name has a header's signature 76 bytes into the directory, the ZIP64 end's and its locator's.
        File two = write("two.zip", asZip64(zip("many/" + "x".repeat(25) + "PK\u0001\u0002", "", "many/many_scenario.lua",
            "version = 3"), false));

        assertEquals(new HashSet<>(Arrays.asList("many/many_scenario.lua", "many/lua")),
            Vault.checkMapZip(zip64, "many").sizes.keySet());
        assertEquals("its entry many/lua is a link (Zip Slip)",
            assertThrows(ZipException.class, () -> Vault.checkMapZip(link, "many")).getMessage());
        assertEquals("it has a central directory before its ZIP64 end and another before its end",
            assertThrows(ZipException.class, () -> Vault.checkMapZip(two, "many")).getMessage());
    }

    /**
     * A map zip's names have 1,024 bytes at most, far more than a map's: the checks keep each name until it unpacks, and a
     * zip of the client's 512 MiB holds hundreds of megabytes of names.
     */
    @Test
    public void aMapZipsNamesHave1024BytesAtMost() throws IOException {
        String scenario = "many/many_scenario.lua";
        // Folders of 254 bytes' names, as no file or folder name may have more than 255.
        String atMostName = "many/" + ("a".repeat(254) + "/").repeat(3) + "a".repeat(254);
        File atMost = write("at-most.zip", zip(scenario, "version = 3", atMostName, ""));
        File more = write("more.zip", zip(scenario, "version = 3", atMostName + "a", ""));

        assertEquals(1024, atMostName.length());
        Vault.checkMapZip(atMost, "many");
        assertEquals("its entry many/" + "a".repeat(27) + "... has a name of more than 1024 bytes, far longer than a map's",
            assertThrows(ZipException.class, () -> Vault.checkMapZip(more, "many")).getMessage());
    }

    /**
     * A map zip's file and folder names have 255 bytes at most, NAME_MAX of the volumes where Android keeps the app's files:
     * a longer one failed only where it unpacked, which the commit answered as the phone's storage failing.
     */
    @Test
    public void aMapZipsFileAndFolderNamesHave255BytesAtMost() throws IOException {
        String scenario = "many/many_scenario.lua";
        // Two bytes in UTF-8 each: 127 of them and an "a" are 255 bytes.
        File atMost = write("at-most.zip", zip(scenario, "version = 3", "many/" + "é".repeat(127) + "a", "",
            "many/" + "b".repeat(255) + "/c", ""));
        File file = write("file.zip", zip(scenario, "version = 3", "many/" + "é".repeat(128), ""));
        File folder = write("folder.zip", zip(scenario, "version = 3", "many/" + "b".repeat(256) + "/c", ""));

        Vault.checkMapZip(atMost, "many");
        assertEquals("its entry many/" + "é".repeat(13) + "�... has a file or folder name of more than 255 bytes, "
            + "more than a volume takes", assertThrows(ZipException.class, () -> Vault.checkMapZip(file, "many")).getMessage());
        assertEquals("its entry many/" + "b".repeat(27) + "... has a file or folder name of more than 255 bytes, more than a "
            + "volume takes", assertThrows(ZipException.class, () -> Vault.checkMapZip(folder, "many")).getMessage());
    }

    /**
     * A map zip's names and comments are UTF-8, which the checks read in its directory themselves: Java 17's ZipFile refuses
     * others, but Android's takes them with those bytes replaced, and the map unpacked with names that it does not have.
     */
    @Test
    public void aMapZipsNamesAndCommentsAreUtf8AsTheChecksReadThem() throws IOException {
        Charset windows = Charset.forName("IBM437");
        String scenario = "many/many_scenario.lua";
        File name = write("name.zip", zip(windows, null, scenario, "version = 3", "many/Décor.dds", "decal"));
        File comment = write("comment.zip", zip(windows, "Décor", scenario, "version = 3"));

        for (File zip : new File[] {name, comment}) {
            ZipException e = assertThrows(zip.getName(), ZipException.class, () -> Vault.checkMapZip(zip, "many"));
            assertEquals(zip.getName(), "an entry's name or comment is not UTF-8, as older tools on Windows write them",
                e.getMessage());
            assertTrue(zip.getName(), e.getCause() instanceof CharacterCodingException);
        }
    }

    /**
     * A map zip's central directory has 16 MiB at most, far more than a map's: ZipFile holds it whole in memory, which the
     * comments or extra fields of a zip within the client's 512 MiB could fill.
     */
    @Test
    public void aMapZipsCentralDirectoryHas16MiBAtMost() throws IOException {
        String comment = "c".repeat(60_000);
        // About 16.2 and 18 MB.
        File atMost = write("at-most.zip", zip(StandardCharsets.UTF_8, comment, map("many", 270)));
        File more = write("more.zip", zip(StandardCharsets.UTF_8, comment, map("many", 300)));

        Vault.checkMapZip(atMost, "many");
        assertEquals("its central directory has more than 16777216 bytes, far more than a map's",
            assertThrows(ZipException.class, () -> Vault.checkMapZip(more, "many")).getMessage());
    }

    private File write(String name, byte[] bytes) throws IOException {
        File file = new File(folder.getRoot(), name);
        Files.write(file.toPath(), bytes);
        return file;
    }

    /** The map {@code folder}'s scenario and empty files in its folder e/, {@code entries} in all, as zip's names and texts. */
    static String[] map(String folder, int entries) {
        String[] nameText = new String[2 * entries];
        nameText[0] = folder + "/" + folder + "_scenario.lua";
        nameText[1] = "version = 3";
        for (int i = 1; i < entries; ++i) {
            nameText[2 * i] = folder + "/e/" + i;
            nameText[2 * i + 1] = "";
        }
        return nameText;
    }

    /** A zip of these entries, each name followed by its text, a name with a / at its end a folder's. */
    static byte[] zip(String... nameText) throws IOException {
        return zip(StandardCharsets.UTF_8, null, nameText);
    }

    /**
     * A zip of these entries with their names, and {@code comment} on each when it is not null, in the code page
     * {@code names}, as an older tool on Windows writes them in its own: ZIP's UTF-8 flag goes with UTF-8 alone.
     */
    static byte[] zip(Charset names, String comment, String... nameText) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, names)) {
            for (int i = 0; i < nameText.length; i += 2) {
                ZipEntry entry = new ZipEntry(nameText[i]);
                entry.setComment(comment);
                zip.putNextEntry(entry);
                zip.write(nameText[i + 1].getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    /** {@code zip} with its entry {@code name} a Unix symbolic link in its central directory, as Info-ZIP stores one. */
    static byte[] asLink(byte[] zip, String name) {
        byte[] bytes = zip.clone();
        int at = Header.CENTRAL.of(bytes, name);
        // Made by Unix, and the mode lrwxrwxrwx in the external attributes' high half.
        bytes[at + 5] = 3;
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(at + 38, 0120777 << 16);
        return bytes;
    }

    /** {@code zip} with {@code size} as its entry {@code name}'s length unpacked in its central directory alone. */
    static byte[] withSize(byte[] zip, String name, int size) {
        byte[] bytes = zip.clone();
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(Header.CENTRAL.of(bytes, name) + 24, size);
        return bytes;
    }

    /**
     * {@code zip} with its entry {@code name}'s own header naming it {@code local}, of as many bytes, while its central
     * directory's header names it as before.
     */
    static byte[] withLocalName(byte[] zip, String name, byte[] local) {
        return withName(zip, Header.LOCAL, name, local);
    }

    /** {@code zip} with its entry {@code name}'s header in its central directory naming it {@code central}, of as many bytes. */
    static byte[] withCentralName(byte[] zip, String name, byte[] central) {
        return withName(zip, Header.CENTRAL, name, central);
    }

    private static byte[] withName(byte[] zip, Header header, String name, byte[] other) {
        byte[] bytes = zip.clone();
        assertEquals(name.getBytes(StandardCharsets.UTF_8).length, other.length);
        System.arraycopy(other, 0, bytes, header.of(bytes, name) + header.nameAt, other.length);
        return bytes;
    }

    /**
     * {@code zip}, which has no comment, without its entry {@code name}'s header in its central directory: the entry's own
     * header and data stay where they are, between the others'.
     */
    static byte[] withoutCentral(byte[] zip, String name) {
        int at = Header.CENTRAL.of(zip, name);
        ByteBuffer header = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
        int length = Header.CENTRAL.nameAt + (header.getShort(at + 28) & 0xFFFF) + (header.getShort(at + 30) & 0xFFFF)
            + (header.getShort(at + 32) & 0xFFFF);
        byte[] bytes = new byte[zip.length - length];
        System.arraycopy(zip, 0, bytes, 0, at);
        System.arraycopy(zip, at + length, bytes, at, bytes.length - at);
        // Its end: an entry fewer on its disk and in all, and a directory shorter by the header.
        ByteBuffer end = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int endAt = bytes.length - 22;
        assertEquals(0x06054b50, end.getInt(endAt));
        end.putShort(endAt + 8, (short) (end.getShort(endAt + 8) - 1));
        end.putShort(endAt + 10, (short) (end.getShort(endAt + 10) - 1));
        end.putInt(endAt + 12, end.getInt(endAt + 12) - length);
        return bytes;
    }

    /**
     * {@code zip}, which has no comment, with {@code size} as its entry {@code name}'s length unpacked in its central
     * directory alone: in ZIP64's extra field, as a zip says a length of 4 GB or more, which the header's own field leaves to it.
     */
    static byte[] withZip64Size(byte[] zip, String name, long size) {
        int at = Header.CENTRAL.of(zip, name);
        ByteBuffer header = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals("no extra field yet", 0, header.getShort(at + 30));
        int extraAt = at + Header.CENTRAL.nameAt + (header.getShort(at + 28) & 0xFFFF);
        ByteBuffer bytes = ByteBuffer.allocate(zip.length + 12).order(ByteOrder.LITTLE_ENDIAN);
        // ZIP64's extra field: its id, its length, and the entry's length unpacked.
        bytes.put(zip, 0, extraAt).putShort((short) 1).putShort((short) 8).putLong(size).put(zip, extraAt, zip.length - extraAt);
        bytes.putInt(at + 24, -1).putShort(at + 30, (short) 12);
        int endAt = bytes.capacity() - 22;
        bytes.putInt(endAt + 12, bytes.getInt(endAt + 12) + 12);
        return bytes.array();
    }

    /** {@code zip}, which has no comment, with {@code count} as its end's count of its entries, on its disk and in all. */
    static byte[] withEndCount(byte[] zip, int count) {
        byte[] bytes = zip.clone();
        ByteBuffer end = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int endAt = bytes.length - 22;
        assertEquals(0x06054b50, end.getInt(endAt));
        end.putShort(endAt + 8, (short) count).putShort(endAt + 10, (short) count);
        return bytes;
    }

    /**
     * {@code zip}, which has no comment, with ZIP64's end of its central directory and its locator before its own end, whose
     * fields leave the count, the size and the place of the directory to ZIP64's where {@code leftToZip64}, as writers that
     * write ZIP64 for any zip, and else keep their values, as Info-ZIP's zip writes a zip that it streams.
     */
    static byte[] asZip64(byte[] zip, boolean leftToZip64) {
        ByteBuffer in = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
        int endAt = zip.length - 22;
        assertEquals(0x06054b50, in.getInt(endAt));
        long entries = in.getShort(endAt + 10) & 0xFFFF;
        long size = in.getInt(endAt + 12) & 0xFFFFFFFFL;
        long offset = in.getInt(endAt + 16) & 0xFFFFFFFFL;
        ByteBuffer bytes = ByteBuffer.allocate(zip.length + 56 + 20).order(ByteOrder.LITTLE_ENDIAN);
        bytes.put(zip, 0, endAt);
        // ZIP64's end: its signature, its length after this field, the versions, the disks, its entries on its disk and in
        // all, and the directory's size and place.
        bytes.putInt(0x06064b50).putLong(44).putShort((short) 45).putShort((short) 45).putInt(0).putInt(0).putLong(entries)
            .putLong(entries).putLong(size).putLong(offset);
        // Its locator: the disk with it, where it is, and the disks.
        bytes.putInt(0x07064b50).putInt(0).putLong(endAt).putInt(1);
        // The zip's own end.
        short count = (short) (leftToZip64 ? 0xFFFF : entries);
        bytes.putInt(0x06054b50).putShort((short) 0).putShort((short) 0).putShort(count).putShort(count)
            .putInt(leftToZip64 ? -1 : (int) size).putInt(leftToZip64 ? -1 : (int) offset).putShort((short) 0);
        return bytes.array();
    }

    /**
     * {@code zip}, which has no comment, with a second end, of an empty directory, as the comment of its last entry
     * {@code last}'s header in its central directory, whose own comment runs to the zip's last byte: the zip's own end, and a
     * byte after it, with which ZipFile reads the zip's own end all the same.
     */
    static byte[] withEndInComment(byte[] zip, String last) {
        int endAt = lastHeaderEnd(zip, last);
        ByteBuffer bytes = ByteBuffer.allocate(zip.length + 22 + 1).order(ByteOrder.LITTLE_ENDIAN);
        // The second end: no disks, no entries, an empty directory at 0, and its comment's length.
        bytes.put(zip, 0, endAt).putInt(0x06054b50).putShort((short) 0).putShort((short) 0).putShort((short) 0)
            .putShort((short) 0).putInt(0).putInt(0).putShort((short) (22 + 1)).put(zip, endAt, 22);
        bytes.putShort(Header.CENTRAL.of(zip, last) + 32, (short) 22);
        int end = endAt + 22;
        bytes.putInt(end + 12, bytes.getInt(end + 12) + 22);
        return bytes.array();
    }

    /**
     * {@code zip}, which has no comment, with ZIP64's end of an empty directory and its locator in an extra block, of an id
     * that no tool knows, of its last entry {@code last}'s header in its central directory, right before the zip's own end,
     * which leaves its count to ZIP64's and keeps the directory's size and place.
     */
    static byte[] withZip64EndInExtra(byte[] zip, String last) {
        int endAt = lastHeaderEnd(zip, last);
        int at = Header.CENTRAL.of(zip, last);
        assertEquals("no extra field yet", 0, ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN).getShort(at + 30));
        int block = 4 + 56 + 20;
        ByteBuffer bytes = ByteBuffer.allocate(zip.length + block).order(ByteOrder.LITTLE_ENDIAN);
        bytes.put(zip, 0, endAt).putShort((short) 0x6666).putShort((short) (block - 4));
        int zip64At = bytes.position();
        bytes.putInt(0x06064b50).putLong(44).putShort((short) 45).putShort((short) 45).putInt(0).putInt(0).putLong(0)
            .putLong(0).putLong(0).putLong(0);
        bytes.putInt(0x07064b50).putInt(0).putLong(zip64At).putInt(1).put(zip, endAt, 22);
        bytes.putShort(at + 30, (short) block);
        int end = endAt + block;
        bytes.putShort(end + 8, (short) 0xFFFF).putShort(end + 10, (short) 0xFFFF).putInt(end + 12, bytes.getInt(end + 12) + block);
        return bytes.array();
    }

    /** Where {@code zip}'s end begins, which has no comment, and its last entry {@code last}'s header in its directory ends. */
    private static int lastHeaderEnd(byte[] zip, String last) {
        int endAt = zip.length - 22;
        ByteBuffer header = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(0x06054b50, header.getInt(endAt));
        int at = Header.CENTRAL.of(zip, last);
        assertEquals("its last header", endAt, at + Header.CENTRAL.nameAt + (header.getShort(at + 28) & 0xFFFF)
            + (header.getShort(at + 30) & 0xFFFF) + (header.getShort(at + 32) & 0xFFFF));
        return endAt;
    }

    /**
     * {@code zip}, which has no comment, with a ZIP64 locator that leads to {@code offset} right before its own end, which
     * leaves its count to ZIP64's.
     */
    static byte[] withZip64Locator(byte[] zip, long offset) {
        int endAt = zip.length - 22;
        ByteBuffer bytes = ByteBuffer.allocate(zip.length + 20).order(ByteOrder.LITTLE_ENDIAN);
        bytes.put(zip, 0, endAt).putInt(0x07064b50).putInt(0).putLong(offset).putInt(1).put(zip, endAt, 22);
        int end = endAt + 20;
        assertEquals(0x06054b50, bytes.getInt(end));
        bytes.putShort(end + 8, (short) 0xFFFF).putShort(end + 10, (short) 0xFFFF);
        return bytes.array();
    }

    /** {@code zip} with a bit of its entry {@code name}'s own header's signature flipped, as a damaged download has it. */
    static byte[] withDamagedLocalHeader(byte[] zip, String name) {
        byte[] bytes = zip.clone();
        bytes[Header.LOCAL.of(bytes, name)] ^= 1;
        return bytes;
    }

    /** An entry's headers in a zip: its own, before its data, and its central directory's. */
    private enum Header {
        LOCAL(0x04034b50, 26, 30),
        CENTRAL(0x02014b50, 28, 46);

        final int signature;
        /** Where in the header its name's length is, and where its name begins. */
        final int nameLengthAt;
        final int nameAt;

        Header(int signature, int nameLengthAt, int nameAt) {
            this.signature = signature;
            this.nameLengthAt = nameLengthAt;
            this.nameAt = nameAt;
        }

        /** Where {@code zip}'s header of this kind for its entry {@code entry} begins. */
        int of(byte[] zip, String entry) {
            byte[] wanted = entry.getBytes(StandardCharsets.UTF_8);
            ByteBuffer header = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
            for (int at = 0; at + nameAt + wanted.length <= zip.length; ++at) {
                if (header.getInt(at) == signature && (header.getShort(at + nameLengthAt) & 0xFFFF) == wanted.length
                    && Arrays.equals(Arrays.copyOfRange(zip, at + nameAt, at + nameAt + wanted.length), wanted)) {
                    return at;
                }
            }
            throw new AssertionError("no " + this + " header of " + entry);
        }
    }
}
