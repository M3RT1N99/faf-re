package io.github.m3rt1n99.fafre;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;
import org.junit.rules.TemporaryFolder;

/**
 * The FAF client's inbox (Inbox, the status provider's files_begin, files_commit and files_drop): a begin's parts, their
 * offsets, records, room and grants; the client's write through a part's URI, as InboxProvider opens it; a commit's checks
 * in the contract's order, each failure's code, and the map's folder whole in the game's vault after it, with nothing left
 * in the inbox; a drop; and one entry's calls one at a time. Each failure's code and line is what the call answers.
 */
public class InboxTest {
    private static final String MAP = "maps/scmp_007.zip";
    /** MD5s of FAF's form, which none of the test's files has. */
    private static final String MD5_A = "0123456789abcdef0123456789abcdef";
    private static final String MD5_B = "fedcba9876543210fedcba9876543210";
    private static final long NO_SIZE = -1;
    private static final long SPARE = Room.SPARE_BYTES;
    /** 16 KiB, the most a block has on the volumes where Android keeps the app's files. */
    private static final int BLOCK = 16 << 10;
    private static final String CORRUPT_END = ": its part is deleted, to be written again from 0";
    private static final String OTHER_KIND = "is of a kind that game_data's files does not name: this build takes maps alone";
    private static final String NO_FORM = "is of none of the forms game/<version>/<name>, maps/<folder>.zip and "
        + "mods/<uid>/<file>";

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private Storage mStorage;
    private RoomTest.Fake mRoom;
    private Grants mGrants;
    private Inbox mInbox;

    /** Android's grants as the inbox asks for them: the URIs granted and those revoked, in turn. */
    private static final class Grants implements Inbox.Grants {
        final List<String> granted = new ArrayList<>();
        final List<String> revoked = new ArrayList<>();

        @Override
        public void grant(String uri) {
            granted.add(uri);
        }

        @Override
        public void revoke(String uri) {
            revoked.add(uri);
        }
    }

    /** A room that holds its first claim until the test lets it go, and counts the claims, those at once among them. */
    private static final class HeldRoom extends Room {
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger claims = new AtomicInteger();
        final AtomicInteger inside = new AtomicInteger();
        final AtomicInteger mostAtOnce = new AtomicInteger();

        @Override
        long allocatable() {
            return 4_000_000_000L;
        }

        @Override
        void allocate(long bytes) throws IOException {
            mostAtOnce.accumulateAndGet(inside.incrementAndGet(), Math::max);
            try {
                if (claims.incrementAndGet() == 1) {
                    held.countDown();
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IOException("never released");
                    }
                }
            } catch (InterruptedException e) {
                throw new IOException(e);
            } finally {
                inside.decrementAndGet();
            }
        }
    }

    @Before
    public void inbox() {
        mStorage = new Storage(folder.getRoot());
        mRoom = new RoomTest.Fake(4_000_000_000L);
        mGrants = new Grants();
        mInbox = new Inbox(mStorage, mRoom, mGrants);
    }

    private static Map<String, Object> extras(Object... nameValue) {
        Map<String, Object> extras = new HashMap<>();
        for (int i = 0; i < nameValue.length; i += 2) {
            extras.put((String) nameValue[i], nameValue[i + 1]);
        }
        return extras;
    }

    private Inbox.Begun begin(String entry, long size, String md5) throws Inbox.Failure {
        return begin(new String[] {entry}, new long[] {size}, new String[] {md5});
    }

    private Inbox.Begun begin(String[] entries, long[] sizes, String[] md5s) throws Inbox.Failure {
        return mInbox.begin(extras(Inbox.VERSION, 0, Inbox.ENTRIES, entries, Inbox.SIZES, sizes, Inbox.MD5S, md5s));
    }

    private boolean commit(String entry) throws Inbox.Failure {
        return mInbox.commit(extras(Inbox.ENTRY, entry));
    }

    /** The client's write through {@code uri} as InboxProvider opens it: "wa" goes on at the part's end, "wt" starts it over. */
    private void write(String uri, byte[] bytes, String mode) throws IOException {
        Inbox.open(mStorage, path(uri), part -> {
            try (OutputStream out = new FileOutputStream(part, "wa".equals(mode))) {
                out.write(bytes);
            }
            return part;
        });
    }

    /** {@code entry} begun with its zip's size and MD5, and the zip written: its URI. */
    private String bring(String entry, byte[] zip) throws Exception {
        String uri = begin(entry, zip.length, md5(zip)).uris[0];
        write(uri, zip, "wt");
        return uri;
    }

    /** The part that InboxProvider opens for {@code uri}. */
    private File part(String uri) throws IOException {
        return Inbox.open(mStorage, path(uri), part -> part);
    }

    private void assertOpensNoMore(String uri) {
        assertThrows(uri, FileNotFoundException.class, () -> part(uri));
    }

    private static List<String> path(String uri) {
        String start = "content://" + Inbox.AUTHORITY + "/";
        assertTrue(uri, uri.startsWith(start));
        return Arrays.asList(uri.substring(start.length()).split("/"));
    }

    private File vaultMaps() {
        return new File(GameReport.vault(mStorage), "maps");
    }

    private File inboxMaps() {
        return new File(mStorage.inbox(), "maps");
    }

    private static List<String> list(File dir) {
        String[] names = dir.list();
        List<String> sorted = names != null ? new ArrayList<>(Arrays.asList(names)) : new ArrayList<>();
        Collections.sort(sorted);
        return sorted;
    }

    private static String read(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static String md5(byte[] bytes) throws Exception {
        return Callers.hex(MessageDigest.getInstance("MD5").digest(bytes));
    }

    /** A map's zip as FAF's vault has it: its folder at the top, in another case than its name, and more than its scenario. */
    private static byte[] scmp007() throws IOException {
        return VaultTest.zip("SCMP_007/", "", "SCMP_007/SCMP_007_scenario.lua", "version = 3", "SCMP_007/SCMP_007.scmap", "map",
            "SCMP_007/env/decals/x.dds", "decal");
    }

    private static Inbox.Failure failure(Inbox.Code code, ThrowingRunnable call) {
        Inbox.Failure failure = assertThrows(Inbox.Failure.class, call);
        assertEquals(failure.getMessage(), code, failure.code);
        return failure;
    }

    private static void assertArguments(String message, ThrowingRunnable call) {
        assertEquals(message, failure(Inbox.Code.ARGUMENTS, call).getMessage());
    }

    // --- files_begin ---------------------------------------------------------------------------------

    @Test
    public void aNewPartHasAUriOfItsOwnAtOffset0WhichTheClientMayWriteOnceTheRoomIsClaimed() throws Exception {
        Inbox.Begun begun = begin(MAP, 300, "");

        assertTrue(begun.uris[0], begun.uris[0].matches("content://io\\.github\\.m3rt1n99\\.fafre\\.inbox/maps/[0-9a-f]{32}"));
        assertArrayEquals(new long[] {0}, begun.offsets);
        assertEquals(Collections.emptyList(), begun.skipped);
        assertEquals(Collections.emptyList(), begun.unwanted);
        assertFalse("version 0 is no version", begun.ready);
        assertEquals(Collections.singletonList(begun.uris[0]), mGrants.granted);
        assertEquals("what is left, with the spare", Collections.singletonList(300 + SPARE), mRoom.claims);
        assertEquals(new File(inboxMaps(), "scmp_007/scmp_007.zip"), part(begun.uris[0]));
        assertNotEquals("another map's part has a URI of its own", begun.uris[0], begin("maps/x1mp_005.zip", 300, "").uris[0]);
    }

    /** The record outlives either app's process: a later begin, of another process's inbox, goes on from the part. */
    @Test
    public void aLaterBeginGoesOnFromThePartWithTheSameUri() throws Exception {
        String uri = begin(MAP, 300, MD5_A).uris[0];
        write(uri, new byte[100], "wt");

        Inbox.Begun later = new Inbox(mStorage, mRoom, mGrants).begin(extras(Inbox.ENTRIES, new String[] {MAP},
            Inbox.SIZES, new long[] {300}, Inbox.MD5S, new String[] {MD5_A}));
        assertEquals(uri, later.uris[0]);
        assertArrayEquals(new long[] {100}, later.offsets);

        write(uri, new byte[50], "wa");
        assertArrayEquals("an MD5 in another case is the same", new long[] {150},
            begin(MAP, 300, MD5_A.toUpperCase(Locale.ROOT)).offsets);
        assertEquals(Arrays.asList(300 + SPARE, 200 + SPARE, 150 + SPARE), mRoom.claims);
        assertEquals(Arrays.asList(uri, uri, uri), mGrants.granted);
        assertEquals(150, Inbox.bytes(mStorage));
    }

    @Test
    public void aBeginStartsThePartOverForAnMd5OrASizeThatBothBeginsNameAndThatDiffer() throws Exception {
        String uri = begin(MAP, 300, MD5_A).uris[0];
        write(uri, new byte[100], "wt");

        Inbox.Begun otherMd5 = begin(MAP, 300, MD5_B);
        assertArrayEquals(new long[] {0}, otherMd5.offsets);
        assertEquals("its URI stays", uri, otherMd5.uris[0]);
        assertEquals(0, part(uri).length());

        write(uri, new byte[100], "wt");
        assertArrayEquals("another size", new long[] {0}, begin(MAP, 400, MD5_B).offsets);
        assertEquals(0, part(uri).length());

        // What one begin names alone keeps the part: an MD5, and a size.
        write(uri, new byte[100], "wt");
        assertArrayEquals(new long[] {100}, begin(MAP, 400, "").offsets);
        assertArrayEquals(new long[] {100}, begin(MAP, 400, MD5_A).offsets);
        assertArrayEquals(new long[] {100}, begin(MAP, NO_SIZE, MD5_A).offsets);
        assertEquals(100, part(uri).length());
    }

    @Test
    public void aSizeThatALaterBeginNamesFirstKeepsThePart() throws Exception {
        String uri = begin(MAP, NO_SIZE, "").uris[0];
        write(uri, new byte[100], "wt");

        assertArrayEquals(new long[] {100}, begin(MAP, 300, "").offsets);
        assertEquals(100, part(uri).length());
        assertEquals(Arrays.asList(536_870_912 + SPARE, 200 + SPARE), mRoom.claims);
    }

    @Test
    public void aPartLongerThanItsSizeStartsOver() throws Exception {
        String uri = begin(MAP, NO_SIZE, "").uris[0];
        write(uri, new byte[400], "wt");

        assertArrayEquals(new long[] {0}, begin(MAP, 300, "").offsets);
        assertEquals(0, part(uri).length());
    }

    /** Each size less its part's length, 512 MiB for each size no server said, and the spare on top, before any grant. */
    @Test
    public void theRoomClaimedIsWhatIsLeftOfEachPartWithTheSpare() throws Exception {
        String uri = begin(MAP, 300, "").uris[0];
        write(uri, new byte[100], "wt");
        mRoom.claims.clear();
        mGrants.granted.clear();

        begin(new String[] {MAP, "maps/x1mp_005.zip", "maps/desert_arena.v0002.zip"}, new long[] {300, NO_SIZE, 1000},
            new String[] {"", "", ""});

        assertEquals(Collections.singletonList(200 + 536_870_912L + 1000 + SPARE), mRoom.claims);
        assertEquals(3, mGrants.granted.size());
    }

    @Test
    public void aBeginThatDoesNotFitIsNoRoomWithTheBytesToFreeAndChangesNothing() throws Exception {
        String uri = begin(MAP, 300, MD5_A).uris[0];
        write(uri, new byte[100], "wt");
        mGrants.granted.clear();
        // The begin needs 300 of a part started over, a map's 512 MiB, and the spare: 636,871,212 bytes.
        mRoom = new RoomTest.Fake(300 + 536_870_912L + SPARE - 1_500_000);
        mInbox = new Inbox(mStorage, mRoom, mGrants);

        Inbox.Failure noRoom = failure(Inbox.Code.NO_ROOM, () -> begin(new String[] {MAP, "maps/x1mp_005.zip"},
            new long[] {300, NO_SIZE}, new String[] {MD5_B, ""}));

        assertEquals(1_500_000, noRoom.bytesToFree);
        assertEquals("the download of 2 files needs 637 MB: free 2 MB more on the phone", noRoom.getMessage());
        assertEquals("no grant", Collections.emptyList(), mGrants.granted);
        assertEquals("the part as it was", 100, part(uri).length());
        assertEquals("no record of the other", Collections.singletonList("scmp_007"), list(inboxMaps()));
        assertEquals("the record as it was: its MD5 keeps the part", 100,
            new Inbox(mStorage, new RoomTest.Fake(4_000_000_000L), mGrants).begin(extras(Inbox.ENTRIES, new String[] {MAP},
                Inbox.SIZES, new long[] {300}, Inbox.MD5S, new String[] {MD5_A})).offsets[0]);
    }

    @Test
    public void aBeginWithNothingLeftToWriteClaimsNoRoom() throws Exception {
        String uri = begin(MAP, 100, "").uris[0];
        write(uri, new byte[100], "wt");
        mRoom.claims.clear();

        Inbox.Begun whole = begin(MAP, 100, "");

        assertArrayEquals("a part as long as its size goes to its commit at once", new long[] {100}, whole.offsets);
        assertEquals(Collections.emptyList(), mRoom.claims);
    }

    /** The SCFA import's maps or the game's vault's, which a start takes: no URI, and what the inbox had of it goes. */
    @Test
    public void aMapThePhoneHasIsSkippedAndWhatTheInboxHadOfItGoes() throws Exception {
        String uri = begin(MAP, 300, "").uris[0];
        write(uri, new byte[100], "wt");
        // A start of the game fetched it meanwhile, in any case.
        GameFiles.write(new File(vaultMaps(), "SCMP_007/SCMP_007_scenario.lua"), "version = 3");
        GameFiles.write(new File(mStorage.scfa, "maps/X1MP_005/X1MP_005_scenario.lua"), "version = 3");
        mRoom.claims.clear();

        Inbox.Begun begun = begin(new String[] {MAP, "maps/x1mp_005.zip"}, new long[] {300, 500}, new String[] {"", ""});

        assertArrayEquals(new String[] {null, null}, begun.uris);
        assertArrayEquals(new long[] {-1, -1}, begun.offsets);
        assertEquals(Arrays.asList(MAP, "maps/x1mp_005.zip"), begun.skipped);
        assertEquals("nothing to write", Collections.emptyList(), mRoom.claims);
        assertEquals(Collections.singletonList(uri), mGrants.revoked);
        assertEquals(Collections.emptyList(), list(inboxMaps()));
        assertOpensNoMore(uri);
    }

    @Test
    public void aBeginsVersionIsReadyWhenItsFilesAre() throws Exception {
        GameFilesTest.makeReady(mStorage, 3845);

        assertTrue(mInbox.begin(extras(Inbox.VERSION, 3845, Inbox.ENTRIES, new String[0], Inbox.SIZES, new long[0],
            Inbox.MD5S, new String[0])).ready);
        assertFalse(mInbox.begin(extras(Inbox.VERSION, 3846, Inbox.ENTRIES, new String[0], Inbox.SIZES, new long[0],
            Inbox.MD5S, new String[0])).ready);
        assertFalse("without a version", mInbox.begin(extras(Inbox.ENTRIES, new String[] {MAP}, Inbox.SIZES, new long[] {1},
            Inbox.MD5S, new String[] {""})).ready);
    }

    @Test
    public void anEntryOfAKindThatFilesDoesNotNameOrOfNoFormIsArguments() {
        String[][] entries = {
            {"mods/e7846e9b-23a4-4b95-ae3a-fb69b289a585/m28ai.v0247.zip", OTHER_KIND},
            {"game/3841/lua.nx2", OTHER_KIND},
            {"game/3841/init_faf.lua", OTHER_KIND},
            {"maps/scmp_007", NO_FORM},
            {"maps/scmp_007.ZIP", NO_FORM},
            {"MAPS/scmp_007.zip", NO_FORM},
            {"scmp_007.zip", NO_FORM},
            {"", NO_FORM}};
        for (String[] entry : entries) {
            assertArguments("files_begin's entry " + entry[0] + " " + entry[1], () -> begin(entry[0], 300, ""));
        }
        assertArguments("files_commit's entry game/3841/lua.nx2 " + OTHER_KIND, () -> commit("game/3841/lua.nx2"));
        assertArguments("files_drop's entry mods/e7846e9b/m.zip " + OTHER_KIND,
            () -> mInbox.drop(extras(Inbox.ENTRIES, new String[] {"mods/e7846e9b/m.zip"})));
        assertEquals(Collections.emptyList(), mGrants.granted);
    }

    @Test
    public void aMapEntrysFolderIsByMapsRule() throws Exception {
        String rule = "names no map folder (1 to 64 of a-z, 0-9, _ . -, not . or ..; up to 128 for a generated map, "
            + "neroxis_map_generator_...)";
        for (String bad : new String[] {"maps/SCMP_007.zip", "maps/a/b.zip", "maps/../x.zip", "maps/..zip", "maps/...zip",
            "maps/.zip", "maps/a b.zip", "maps/" + "a".repeat(65) + ".zip",
            "maps/neroxis_map_generator_" + "a".repeat(107) + ".zip"}) {
            assertArguments("files_begin's entry " + bad + " " + rule, () -> begin(bad, 300, ""));
        }
        String generated = "maps/neroxis_map_generator_" + "a".repeat(106) + ".zip";
        assertArrayEquals("128 for a generated map's", new long[] {0}, begin(generated, 300, "").offsets);
    }

    @Test
    public void aBeginNamesEachEntryOnceWithItsSizeAndItsMd5() {
        assertArguments("files_begin has maps/scmp_007.zip twice",
            () -> begin(new String[] {MAP, MAP}, new long[] {1, 1}, new String[] {"", ""}));
        assertArguments("files_begin has 2 entries, 1 sizes and 2 MD5s, not one of each for each entry",
            () -> begin(new String[] {MAP, "maps/x1mp_005.zip"}, new long[] {1}, new String[] {"", ""}));
        assertArguments("files_begin has 1 entries, 1 sizes and 0 MD5s, not one of each for each entry",
            () -> begin(new String[] {MAP}, new long[] {1}, new String[0]));
        assertArguments("files_begin's size of maps/scmp_007.zip is -2, not its length or -1 for none",
            () -> begin(MAP, -2, ""));
        for (String md5 : new String[] {MD5_A.substring(1), MD5_A + "0", "g" + MD5_A.substring(1), " " + MD5_A.substring(1)}) {
            assertArguments("files_begin's MD5 of maps/scmp_007.zip is \"" + md5 + "\", not 32 hex digits or \"\" for none",
                () -> begin(MAP, 1, md5));
        }
        assertArguments("files_begin's entries is missing, not a String[]",
            () -> mInbox.begin(extras(Inbox.SIZES, new long[0], Inbox.MD5S, new String[0])));
        assertArguments("files_begin's sizes is a int[], not a long[]", () -> mInbox.begin(extras(Inbox.ENTRIES,
            new String[] {MAP}, Inbox.SIZES, new int[] {1}, Inbox.MD5S, new String[] {""})));
        assertArguments("files_begin's md5s has null at index 0", () -> mInbox.begin(extras(Inbox.ENTRIES, new String[] {MAP},
            Inbox.SIZES, new long[] {1}, Inbox.MD5S, new String[] {null})));
        assertArguments("files_begin's version is \"0\", not an int of 0 or more", () -> mInbox.begin(extras(Inbox.VERSION, "0",
            Inbox.ENTRIES, new String[0], Inbox.SIZES, new long[0], Inbox.MD5S, new String[0])));
        assertArguments("files_begin's version is -1 (Integer), not an int of 0 or more", () -> mInbox.begin(extras(
            Inbox.VERSION, -1, Inbox.ENTRIES, new String[0], Inbox.SIZES, new long[0], Inbox.MD5S, new String[0])));
        assertEquals(Collections.emptyList(), mGrants.granted);
        assertFalse(inboxMaps().exists());
    }

    /** A part opens by its record, whose id its URI has: a path that names a file of the inbox's opens nothing. */
    @Test
    public void aPartOpensByItsRecordsIdAloneNeverByThePathAsAFiles() throws Exception {
        String uri = begin(MAP, 300, "").uris[0];
        String id = path(uri).get(1);
        GameFiles.write(new File(mStorage.parity, "game/3845/bin/init_ci.lua"), "x");

        for (List<String> other : Arrays.asList(Arrays.asList("maps", MD5_A), Arrays.asList("maps", id.toUpperCase(Locale.ROOT)),
            Arrays.asList("mods", id), Collections.singletonList(id), Arrays.asList("maps", id, "x"), Arrays.asList("maps", "scmp_007"),
            Arrays.asList("maps", "scmp_007", "scmp_007.zip"), Arrays.asList("maps", "..", "..", "game", "3845", "bin", "init_ci.lua"),
            Collections.<String>emptyList())) {
            assertThrows(other.toString(), FileNotFoundException.class, () -> Inbox.open(mStorage, other, part -> part));
        }
        assertEquals(new File(inboxMaps(), "scmp_007/scmp_007.zip"), part(uri));
    }

    // --- files_commit --------------------------------------------------------------------------------

    @Test
    public void aCommitUnpacksTheMapIntoTheVaultWholeAndLeavesNothingInTheInbox() throws Exception {
        byte[] zip = scmp007();
        String uri = bring(MAP, zip);
        assertEquals(zip.length, Inbox.bytes(mStorage));

        assertFalse("not there before", commit(MAP));

        File map = new File(vaultMaps(), "scmp_007");
        assertEquals("version = 3", read(new File(map, "SCMP_007_scenario.lua")));
        assertEquals("map", read(new File(map, "SCMP_007.scmap")));
        assertEquals("decal", read(new File(map, "env/decals/x.dds")));
        assertEquals(Collections.singletonList("scmp_007"), list(vaultMaps()));
        assertEquals("the part, its record and what it unpacked beside it", Collections.emptyList(), list(inboxMaps()));
        assertEquals(0, Inbox.bytes(mStorage));
        assertEquals(Collections.singletonList(uri), mGrants.revoked);
        assertOpensNoMore(uri);
        // Unpacked, its folders scmp_007, env and decals and the one it unpacks into, and its three files' blocks and nodes.
        assertEquals("its size, then its 10 blocks unpacked, each with the spare",
            Arrays.asList(zip.length + SPARE, 10L * BLOCK + SPARE), mRoom.claims);
        assertTrue(StartNeeds.of(mStorage, extras(Launch.EXTRA_MAP, "scmp_007")).mapReady);
    }

    /** A commit is safe to repeat, as after an answer that was lost, and one of a map that got there first is ready too. */
    @Test
    public void aCommitOfAnEntryInItsPlaceAnswersNoFailureAndAlreadyReady() throws Exception {
        bring(MAP, scmp007());
        assertFalse(commit(MAP));
        assertTrue(commit(MAP));

        String uri = bring("maps/x1mp_005.zip", VaultTest.zip("X1MP_005/X1MP_005_scenario.lua", "x"));
        GameFiles.write(new File(vaultMaps(), "x1mp_005/x1mp_005_scenario.lua"), "another download's");
        assertTrue(commit("maps/x1mp_005.zip"));
        assertEquals("another download's", read(new File(vaultMaps(), "x1mp_005/x1mp_005_scenario.lua")));
        assertEquals(Collections.emptyList(), list(inboxMaps()));
        assertTrue(mGrants.revoked.contains(uri));
    }

    @Test
    public void aCommitWithoutABeginIsNoBegin() {
        assertEquals("maps/scmp_007.zip has no begin: files_begin starts its part at 0",
            failure(Inbox.Code.NO_BEGIN, () -> commit(MAP)).getMessage());
    }

    @Test
    public void aShortPartIsShortWithItsLengthAndStaysForTheNextCommit() throws Exception {
        byte[] zip = scmp007();
        String uri = begin(MAP, zip.length, "").uris[0];
        write(uri, Arrays.copyOf(zip, 40), "wt");

        Inbox.Failure shortPart = failure(Inbox.Code.SHORT, () -> commit(MAP));

        assertEquals(40, shortPart.offset);
        assertEquals("maps/scmp_007.zip has 40 of its " + zip.length + " bytes", shortPart.getMessage());
        write(uri, Arrays.copyOfRange(zip, 40, zip.length), "wa");
        assertFalse(commit(MAP));
    }

    /** A part longer than its size is CORRUPT: it is deleted, its record and URI stay, and the client writes it again. */
    @Test
    public void aLongerPartIsCorruptAndWrittenAgainThroughItsUri() throws Exception {
        byte[] zip = scmp007();
        String uri = begin(MAP, zip.length, "").uris[0];
        write(uri, zip, "wt");
        write(uri, new byte[10], "wa");

        assertEquals("maps/scmp_007.zip has " + (zip.length + 10) + " bytes, more than its " + zip.length + CORRUPT_END,
            failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());

        assertFalse(part(uri).exists());
        write(uri, zip, "wt");
        assertFalse(commit(MAP));
    }

    @Test
    public void aPartOfAnotherMd5IsCorrupt() throws Exception {
        byte[] zip = scmp007();
        String uri = begin(MAP, zip.length, MD5_A).uris[0];
        write(uri, zip, "wt");

        assertEquals("maps/scmp_007.zip has the MD5 " + md5(zip) + ", not " + MD5_A + CORRUPT_END,
            failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());

        // A begin with its MD5, in either case, starts the part over at 0 through the same URI.
        Inbox.Begun again = begin(MAP, zip.length, md5(zip).toUpperCase(Locale.ROOT));
        assertEquals(uri, again.uris[0]);
        assertArrayEquals(new long[] {0}, again.offsets);
        write(uri, zip, "wt");
        assertFalse(commit(MAP));
    }

    /** What opens as no zip, as a cut-off file or an error page, is CORRUPT, and so is a part with nothing written. */
    @Test
    public void aPartThatIsNoZipIsCorrupt() throws Exception {
        String uri = begin(MAP, NO_SIZE, "").uris[0];
        assertEquals("maps/scmp_007.zip has nothing written" + CORRUPT_END,
            failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());

        write(uri, "<html>502 Bad Gateway</html>".getBytes(StandardCharsets.UTF_8), "wt");
        String message = failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage();
        assertTrue(message, message.startsWith("maps/scmp_007.zip is no zip that unpacks inside scmp_007/: "));
        assertTrue(message, message.endsWith(CORRUPT_END));

        byte[] zip = scmp007();
        write(uri, Arrays.copyOf(zip, zip.length - 30), "wt");
        failure(Inbox.Code.CORRUPT, () -> commit(MAP));
        assertEquals(Collections.emptyList(), list(vaultMaps()));
    }

    /** The commit's size, for an entry whose begin said none: the whole length the download's response stated. */
    @Test
    public void aCommitsSizeChecksAPartWhoseBeginSaidNone() throws Exception {
        byte[] zip = scmp007();
        Map<String, Object> withSize = extras(Inbox.ENTRY, MAP, Inbox.SIZE, (long) zip.length);
        String uri = begin(MAP, NO_SIZE, "").uris[0];
        write(uri, Arrays.copyOf(zip, 40), "wt");

        assertEquals(40, failure(Inbox.Code.SHORT, () -> mInbox.commit(withSize)).offset);
        write(uri, Arrays.copyOfRange(zip, 40, zip.length), "wa");
        write(uri, new byte[1], "wa");
        failure(Inbox.Code.CORRUPT, () -> mInbox.commit(withSize));
        write(uri, zip, "wt");
        assertFalse(mInbox.commit(withSize));

        assertArguments("files_commit's size is 5 (Integer), not a long of 0 or more",
            () -> mInbox.commit(extras(Inbox.ENTRY, MAP, Inbox.SIZE, 5)));
        assertArguments("files_commit's size is -1 (Long), not a long of 0 or more",
            () -> mInbox.commit(extras(Inbox.ENTRY, MAP, Inbox.SIZE, -1L)));
        assertArguments("files_commit's entry is missing, not a String", () -> mInbox.commit(extras()));
    }

    /** A Zip Slip is a corrupt file: every entry lies inside the map's folder, with no absolute path, no "..", no "\". */
    @Test
    public void aZipWithAnEntryOutsideItsFolderIsCorruptAndNothingOfItIsWritten() throws Exception {
        String scenario = "SCMP_007/SCMP_007_scenario.lua";
        for (String outside : new String[] {"other/x.lua", "readme.txt", "/scmp_007/x.lua", "/etc/x.lua", "scmp_007/../x.lua",
            "scmp_007/a/../../x.lua", "scmp_007\\..\\x.lua", "scmp_007", "C:/scmp_007/x.lua"}) {
            bring(MAP, VaultTest.zip(scenario, "version = 3", outside, "x"));

            assertEquals(outside, "maps/scmp_007.zip is no zip that unpacks inside scmp_007/: its entry " + outside
                + " is not inside scmp_007/ (Zip Slip)" + CORRUPT_END, failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());
        }
        assertEquals(Collections.emptyList(), list(vaultMaps()));
        assertEquals("the record alone", Collections.singletonList("record.json"), list(new File(inboxMaps(), "scmp_007")));
        assertFalse(new File(inboxMaps(), "x.lua").exists());
        assertFalse(new File(mStorage.inbox(), "x.lua").exists());
    }

    @Test
    public void aZipWithALinkIsCorrupt() throws Exception {
        byte[] plain = VaultTest.zip("SCMP_007/SCMP_007_scenario.lua", "version = 3", "SCMP_007/lua", "/etc");
        bring(MAP, VaultTest.asLink(plain, "SCMP_007/lua"));

        assertEquals("maps/scmp_007.zip is no zip that unpacks inside scmp_007/: its entry SCMP_007/lua is a link (Zip Slip)"
            + CORRUPT_END, failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());

        bring(MAP, plain);
        assertFalse(commit(MAP));
        assertEquals("a file of its own", "/etc", read(new File(vaultMaps(), "scmp_007/lua")));
    }

    /**
     * A zip with a name or a comment that is not UTF-8, as an older Windows tool writes them in its code page, is CORRUPT,
     * as any that does not open. The checks read the directory's names and comments themselves: Java 17's ZipFile refuses
     * them, while Android's takes them with those bytes replaced. An entry's own header, which alone the unpacking reads, is
     * java.util.zip's: the JDK's ZipInputStream refuses its name, while Android's replaces those bytes, which makes a name
     * that is not in the directory, CORRUPT too.
     */
    @Test
    public void aZipWithANameOrACommentNotInUtf8IsCorrupt() throws Exception {
        Charset windows = Charset.forName("IBM437");
        String scenario = "SCMP_007/SCMP_007_scenario.lua";
        String notUtf8 = "an entry's name or comment is not UTF-8, as older tools on Windows write them" + CORRUPT_END;
        String uri = bring(MAP, VaultTest.zip(windows, null, scenario, "version = 3", "SCMP_007/env/Décor.dds", "decal"));
        assertEquals("maps/scmp_007.zip is no zip that unpacks inside scmp_007/: " + notUtf8,
            failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());

        bring(MAP, VaultTest.zip(windows, "Décor", scenario, "version = 3"));
        assertEquals("maps/scmp_007.zip is no zip that unpacks inside scmp_007/: " + notUtf8,
            failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());

        String decal = "SCMP_007/env/Decor.dds";
        bring(MAP, VaultTest.withLocalName(VaultTest.zip(scenario, "version = 3", decal, "decal"), decal,
            "SCMP_007/env/Décor.dds".getBytes(windows)));
        assertEquals("maps/scmp_007.zip does not unpack as its directory says: " + notUtf8,
            failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());

        assertFalse(part(uri).exists());
        assertEquals("the record alone", Collections.singletonList("record.json"), list(new File(inboxMaps(), "scmp_007")));
        assertEquals(Collections.emptyList(), list(vaultMaps()));
    }

    /**
     * The checks read the names in the zip's central directory, the unpacking those of each entry's own header: an entry whose
     * own header names one that the directory does not, by its exact name, is CORRUPT, before it is written, so that the
     * checks' rules hold for what unpacks.
     */
    @Test
    public void anEntryWhoseOwnHeaderNamesOneItsDirectoryDoesNotIsCorrupt() throws Exception {
        String decal = "SCMP_007/env/x.dds";
        byte[] plain = VaultTest.zip("SCMP_007/SCMP_007_scenario.lua", "version = 3", decal, "decal");
        for (String local : new String[] {"SCMP_007/env/y.dds", "scmp_007/env/x.dds", "SCMP_007/../xx.dds", "OTHER_07/env/x.dds",
            "SCMP_007\\env\\x.dds", "/SCMP_07/env/x.dds"}) {
            bring(MAP, VaultTest.withLocalName(plain, decal, local.getBytes(StandardCharsets.UTF_8)));

            assertEquals(local, "maps/scmp_007.zip does not unpack as its directory says: its entry " + local + " is not in its "
                + "central directory" + CORRUPT_END, failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());
        }
        assertEquals(Collections.emptyList(), list(vaultMaps()));
        assertEquals("the record alone", Collections.singletonList("record.json"), list(new File(inboxMaps(), "scmp_007")));
        bring(MAP, plain);
        assertFalse(commit(MAP));
    }

    /**
     * An entry that the zip's central directory does not list at all, its own header between the others', is CORRUPT: no check
     * saw its name, here outside the map's folder, and its data, none here, are no bytes that the directory says.
     */
    @Test
    public void anEntryThatItsDirectoryDoesNotListIsCorrupt() throws Exception {
        String hidden = "OTHER/hidden.lua";
        bring(MAP, VaultTest.withoutCentral(VaultTest.zip("SCMP_007/SCMP_007_scenario.lua", "version = 3", hidden, ""), hidden));

        assertEquals("maps/scmp_007.zip does not unpack as its directory says: its entry " + hidden + " is not in its central "
            + "directory" + CORRUPT_END, failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());
        assertEquals(Collections.emptyList(), list(vaultMaps()));
    }

    /** A name twice in the zip's central directory is CORRUPT: the unpacking could not tell which of its sizes is whose. */
    @Test
    public void aNameTwiceInItsDirectoryIsCorrupt() throws Exception {
        String a = "SCMP_007/a.lua";
        String b = "SCMP_007/b.lua";
        byte[] aAsB = a.getBytes(StandardCharsets.UTF_8);
        byte[] plain = VaultTest.zip("SCMP_007/SCMP_007_scenario.lua", "version = 3", a, "a", b, "b");
        bring(MAP, VaultTest.withCentralName(VaultTest.withLocalName(plain, b, aAsB), b, aAsB));

        assertEquals("maps/scmp_007.zip is no zip that unpacks inside scmp_007/: its entry " + a + " is in it twice"
            + CORRUPT_END, failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());
        assertEquals(Collections.emptyList(), list(vaultMaps()));
    }

    /** A name twice in the entries' own headers, which the central directory lists once, is CORRUPT. */
    @Test
    public void aNameTwiceInTheEntriesOwnHeadersIsCorrupt() throws Exception {
        String a = "SCMP_007/a.lua";
        String b = "SCMP_007/b.lua";
        byte[] plain = VaultTest.zip("SCMP_007/SCMP_007_scenario.lua", "version = 3", a, "a", b, "b");
        bring(MAP, VaultTest.withLocalName(plain, b, a.getBytes(StandardCharsets.UTF_8)));

        assertEquals("maps/scmp_007.zip does not unpack as its directory says: its entry " + a + " comes twice" + CORRUPT_END,
            failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());
        assertEquals(Collections.emptyList(), list(vaultMaps()));
    }

    /**
     * Each entry of the zip's central directory unpacks: ZipInputStream takes an own header that it cannot read, as a damaged
     * download leaves it, for the end of the entries, so that a map lacked what its directory has after it, its .scmap, or
     * its scenario, where the folder with another's took the map's place.
     */
    @Test
    public void anEntryOfItsDirectoryThatDoesNotUnpackIsCorrupt() throws Exception {
        String scenario = "SCMP_007/SCMP_007_scenario.lua";
        String scmap = "SCMP_007/SCMP_007.scmap";
        bring(MAP, VaultTest.withDamagedLocalHeader(VaultTest.zip(scenario, "version = 3", scmap, "x".repeat(3000)), scmap));

        assertEquals("maps/scmp_007.zip does not unpack as its directory says: its entries' own headers end before its entry "
            + scmap + CORRUPT_END, failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());
        assertEquals(Collections.emptyList(), list(vaultMaps()));

        bring(MAP, VaultTest.withDamagedLocalHeader(VaultTest.zip("SCMP_007/old/OLD_scenario.lua", "version = 3", scenario,
            "version = 3", scmap, "map"), scenario));
        assertEquals("maps/scmp_007.zip does not unpack as its directory says: its entries' own headers end before its entry "
            + scenario + CORRUPT_END, failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());
        assertEquals(Collections.emptyList(), list(vaultMaps()));
    }

    /**
     * A ZIP64 locator that leads out of the zip, where its end leaves its count to ZIP64's, is CORRUPT, as any zip whose
     * directory is not found: the phone's storage did not fail, and the part does not stay for a commit that fails alike.
     */
    @Test
    public void aZip64LocatorThatLeadsOutOfTheZipIsCorrupt() throws Exception {
        for (long offset : new long[] {-5, Long.MAX_VALUE}) {
            String uri = bring(MAP, VaultTest.withZip64Locator(scmp007(), offset));

            assertEquals(offset + "", "maps/scmp_007.zip is no zip that unpacks inside scmp_007/: its ZIP64 end is not where "
                + "its locator says" + CORRUPT_END, failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());
            assertFalse(part(uri).exists());
        }
    }

    @Test
    public void aZipWithoutItsFoldersScenarioIsNoMapAndGoesWithItsRecord() throws Exception {
        String uri = bring(MAP, VaultTest.zip("SCMP_007/SCMP_007.scmap", "map", "SCMP_007/old/SCMP_007_scenario.lua", "deeper"));

        assertEquals("maps/scmp_007.zip: its folder scmp_007/ holds no scenario file",
            failure(Inbox.Code.NO_MAP, () -> commit(MAP)).getMessage());

        assertEquals(Collections.emptyList(), list(inboxMaps()));
        assertEquals(Collections.singletonList(uri), mGrants.revoked);
        assertOpensNoMore(uri);
        failure(Inbox.Code.NO_BEGIN, () -> commit(MAP));
        assertEquals(Collections.emptyList(), list(vaultMaps()));
    }

    @Test
    public void aMapThatDoesNotFitUnpackedIsNoRoomAndItsPartStays() throws Exception {
        byte[] zip = VaultTest.zip("SCMP_007/SCMP_007_scenario.lua", "x".repeat(5000));
        AtomicLong allocatable = new AtomicLong(4_000_000_000L);
        mRoom = new RoomTest.Fake(allocatable::get);
        mInbox = new Inbox(mStorage, mRoom, mGrants);
        String uri = bring(MAP, zip);
        // Its 4 blocks unpacked, the scenario's block and node, its folder and the one it unpacks into, less 1000 bytes.
        allocatable.set(SPARE + 4 * BLOCK - 1000);

        Inbox.Failure noRoom = failure(Inbox.Code.NO_ROOM, () -> commit(MAP));

        assertEquals(1000, noRoom.bytesToFree);
        assertEquals("unpacking the map scmp_007 needs 101 MB: free 1 MB more on the phone", noRoom.getMessage());
        assertEquals(zip.length, part(uri).length());
        allocatable.set(4_000_000_000L);
        assertFalse(commit(MAP));
    }

    /** A map whose data unpack to more than its directory says, as a zip bomb's, is CORRUPT before it outgrows its claim. */
    @Test
    public void aMapThatUnpacksToMoreThanItsDirectorySaysIsCorrupt() throws Exception {
        String scmap = "SCMP_007/SCMP_007.scmap";
        byte[] bomb = VaultTest.withSize(VaultTest.zip("SCMP_007/SCMP_007_scenario.lua", "version = 3", scmap,
            "x".repeat(1 << 20)), scmap, 1000);
        String uri = bring(MAP, bomb);

        assertEquals("maps/scmp_007.zip does not unpack as its directory says: its entry " + scmap + " unpacks to more than "
            + "its 1000 bytes" + CORRUPT_END, failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());

        assertEquals("its size, then the 6 blocks that its directory's 1011 bytes take unpacked",
            Arrays.asList(bomb.length + SPARE, 6L * BLOCK + SPARE), mRoom.claims);
        assertFalse(part(uri).exists());
        assertEquals(Collections.emptyList(), list(vaultMaps()));
    }

    /**
     * Each entry unpacks to no more than its own size in the directory, as the claim of the room counts it: a zip whose data
     * are the bytes its directory says in all, but one entry's those of another, is CORRUPT.
     */
    @Test
    public void anEntryUnpacksToNoMoreThanItsOwnSize() throws Exception {
        String small = "SCMP_007/small.dds";
        String big = "SCMP_007/big.dds";
        byte[] zip = VaultTest.zip("SCMP_007/SCMP_007_scenario.lua", "version = 3", small, "x".repeat(1 << 20), big, "x".repeat(10));
        bring(MAP, VaultTest.withSize(VaultTest.withSize(zip, small, 10), big, 1 << 20));

        assertEquals("maps/scmp_007.zip does not unpack as its directory says: its entry " + small + " unpacks to more than its "
            + "10 bytes" + CORRUPT_END, failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());
        assertEquals(Collections.emptyList(), list(vaultMaps()));
    }

    /**
     * A map's commit claims the room that its entries take on the volume unpacked, not their bytes alone: each file its bytes in
     * whole blocks of 16 KiB, the most a block has on Android, and a block more for its node, as f2fs gives each file one, and
     * each folder that it makes a block, listed or not, the one it unpacks into among them. A zip of many empty entries so
     * needs room that its bytes do not say.
     */
    @Test
    public void aMapClaimsTheBlocksItsEntriesTakeUnpacked() throws Exception {
        List<String> nameText = new ArrayList<>(Arrays.asList("SCMP_007/SCMP_007_scenario.lua", "version = 3",
            "SCMP_007/one.dds", "x".repeat(BLOCK), "SCMP_007/more.dds", "x".repeat(BLOCK + 1), "SCMP_007/listed/", "",
            "SCMP_007/env/decals/x.dds", ""));
        for (int i = 0; i < 100; ++i) {
            nameText.add("SCMP_007/e/" + i);
            nameText.add("");
        }
        byte[] zip = VaultTest.zip(nameText.toArray(new String[0]));
        AtomicLong allocatable = new AtomicLong(4_000_000_000L);
        mRoom = new RoomTest.Fake(allocatable::get);
        mInbox = new Inbox(mStorage, mRoom, mGrants);
        bring(MAP, zip);
        // The folders scmp_007, listed, env, decals and e and the one it unpacks into; the scenario's and one.dds' block and
        // node, more.dds' two blocks and node, and the empty files' nodes.
        long blocks = 6 + 2 + 2 + 3 + 1 + 100;
        long bytes = 11 + BLOCK + BLOCK + 1;
        allocatable.set(SPARE + bytes);

        Inbox.Failure noRoom = failure(Inbox.Code.NO_ROOM, () -> commit(MAP));

        assertEquals(blocks * BLOCK - bytes, noRoom.bytesToFree);
        assertEquals("unpacking the map scmp_007 needs 102 MB: free 2 MB more on the phone", noRoom.getMessage());
        allocatable.set(4_000_000_000L);
        assertFalse(commit(MAP));
        assertEquals(Arrays.asList(zip.length + SPARE, blocks * BLOCK + SPARE), mRoom.claims);
        assertTrue(new File(vaultMaps(), "scmp_007/e/99").isFile());
        assertTrue(new File(vaultMaps(), "scmp_007/listed").isDirectory());
    }

    /** A zip of more than 10,000 entries is CORRUPT, before it claims or writes anything: far more than a map has. */
    @Test
    public void aMapZipOfMoreThan10000EntriesIsCorruptAndNothingOfItIsWritten() throws Exception {
        byte[] zip = VaultTest.zip(VaultTest.map("SCMP_007", 10_001));
        String uri = bring(MAP, zip);

        assertEquals("maps/scmp_007.zip is no zip that unpacks inside scmp_007/: it has more than 10000 entries, far more than "
            + "a map has" + CORRUPT_END, failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());

        assertEquals("its size alone", Collections.singletonList(zip.length + SPARE), mRoom.claims);
        assertFalse(part(uri).exists());
        assertEquals("the record alone", Collections.singletonList("record.json"), list(new File(inboxMaps(), "scmp_007")));
        assertEquals(Collections.emptyList(), list(vaultMaps()));
    }

    /** Sizes that add up to more than any phone holds are CORRUPT, before a claim that a long would not hold with its spare. */
    @Test
    public void aMapZipWhoseSizesAddUpToMoreThanAnyPhoneHoldsIsCorrupt() throws Exception {
        String scmap = "SCMP_007/SCMP_007.scmap";
        byte[] zip = VaultTest.withZip64Size(VaultTest.zip("SCMP_007/SCMP_007_scenario.lua", "version = 3", scmap, "map"), scmap,
            Long.MAX_VALUE);
        bring(MAP, zip);

        assertEquals("maps/scmp_007.zip is no zip that unpacks inside scmp_007/: its entries' sizes add up to more than any "
            + "phone holds" + CORRUPT_END, failure(Inbox.Code.CORRUPT, () -> commit(MAP)).getMessage());
        assertEquals("its size alone", Collections.singletonList(zip.length + SPARE), mRoom.claims);
    }

    /** A generated map that the client made on the phone, of up to 128 characters, comes as any other map. */
    @Test
    public void aGeneratedMapComesAsAnyOther() throws Exception {
        String generated = "neroxis_map_generator_1.12.3_" + "a".repeat(99);
        bring("maps/" + generated + ".zip", VaultTest.zip(generated + "/" + generated + "_scenario.lua", "version = 3"));

        assertFalse(commit("maps/" + generated + ".zip"));

        StartNeeds needs = StartNeeds.of(mStorage, extras(Launch.EXTRA_MAP, generated));
        assertTrue(needs.mapGenerated);
        assertTrue(needs.mapReady);
    }

    // --- files_drop ----------------------------------------------------------------------------------

    @Test
    public void aDropTakesItsEntriesPartsAndMapsAndModsEveryOne() throws Exception {
        String scmp = begin(MAP, 300, "").uris[0];
        write(scmp, new byte[10], "wt");
        String x1mp = begin("maps/x1mp_005.zip", 300, "").uris[0];
        write(x1mp, new byte[20], "wt");
        String desert = begin("maps/desert_arena.v0002.zip", NO_SIZE, "").uris[0];
        assertEquals(30, Inbox.bytes(mStorage));

        mInbox.drop(extras(Inbox.ENTRIES, new String[] {MAP, "maps/never_begun.zip"}));

        assertEquals(Collections.singletonList(scmp), mGrants.revoked);
        assertOpensNoMore(scmp);
        assertEquals(20, Inbox.bytes(mStorage));
        assertEquals(Arrays.asList("desert_arena.v0002", "x1mp_005"), list(inboxMaps()));

        mInbox.drop(extras(Inbox.MAPS_AND_MODS, true));

        assertEquals(new HashSet<>(Arrays.asList(scmp, x1mp, desert)), new HashSet<>(mGrants.revoked));
        assertEquals(3, mGrants.revoked.size());
        assertEquals(Collections.emptyList(), list(inboxMaps()));
        assertEquals(0, Inbox.bytes(mStorage));
        mInbox.drop(extras(Inbox.MAPS_AND_MODS, false));
        mInbox.drop(extras());
    }

    @Test
    public void aDropOfAVersionIsArgumentsInThisBuild() {
        assertArguments("files_drop takes no version: game_data's files names maps alone",
            () -> mInbox.drop(extras(Inbox.VERSION, 3841)));
        assertArguments("files_drop takes no ready_too: game_data's files names maps alone",
            () -> mInbox.drop(extras(Inbox.READY_TOO, false, Inbox.ENTRIES, new String[] {MAP})));
        assertArguments("files_drop's maps_and_mods is \"yes\", not a boolean",
            () -> mInbox.drop(extras(Inbox.MAPS_AND_MODS, "yes")));
        assertArguments("files_drop's entries is \"maps/scmp_007.zip\", not a String[]",
            () -> mInbox.drop(extras(Inbox.ENTRIES, MAP)));
    }

    // --- One entry's calls one at a time ------------------------------------------------------------

    @Test
    public void twoCommitsOfOneEntryNeverBothUnpackAndTheSecondFindsItInPlace() throws Exception {
        bring(MAP, scmp007());
        HeldRoom room = new HeldRoom();
        Inbox inbox = new Inbox(mStorage, room, mGrants);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> first = threads.submit(() -> inbox.commit(extras(Inbox.ENTRY, MAP)));
            assertTrue(room.held.await(10, TimeUnit.SECONDS));
            Future<Boolean> second = threads.submit(() -> inbox.commit(extras(Inbox.ENTRY, MAP)));
            // The first holds the entry's lock in its claim of the room: the second waits for it, and claims nothing.
            Thread.sleep(200);
            assertFalse(second.isDone());
            room.release.countDown();

            assertFalse("the first unpacks", first.get(10, TimeUnit.SECONDS));
            assertTrue("the second finds it in its place", second.get(10, TimeUnit.SECONDS));
        } finally {
            room.release.countDown();
            threads.shutdownNow();
        }
        assertEquals(1, room.claims.get());
        assertEquals(1, room.mostAtOnce.get());
        assertTrue(new File(vaultMaps(), "scmp_007/env/decals/x.dds").isFile());
        assertEquals(Collections.emptyList(), list(inboxMaps()));
    }

    @Test
    public void aDropDuringACommitWaitsForItAndLeavesNoHalfFolderAndNoRecord() throws Exception {
        String uri = bring(MAP, scmp007());
        HeldRoom room = new HeldRoom();
        Inbox inbox = new Inbox(mStorage, room, mGrants);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> commit = threads.submit(() -> inbox.commit(extras(Inbox.ENTRY, MAP)));
            assertTrue(room.held.await(10, TimeUnit.SECONDS));
            Future<Object> drop = threads.submit(() -> {
                inbox.drop(extras(Inbox.MAPS_AND_MODS, true));
                return null;
            });
            Thread.sleep(200);
            assertFalse("the drop waits for the commit", drop.isDone());
            room.release.countDown();

            assertFalse(commit.get(10, TimeUnit.SECONDS));
            drop.get(10, TimeUnit.SECONDS);
        } finally {
            room.release.countDown();
            threads.shutdownNow();
        }
        assertEquals("version = 3", read(new File(vaultMaps(), "scmp_007/SCMP_007_scenario.lua")));
        assertTrue(new File(vaultMaps(), "scmp_007/env/decals/x.dds").isFile());
        assertEquals(Collections.emptyList(), list(inboxMaps()));
        assertEquals(Collections.singletonList(uri), mGrants.revoked);
    }
}
