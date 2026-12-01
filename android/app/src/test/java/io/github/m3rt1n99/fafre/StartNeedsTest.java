package io.github.m3rt1n99.fafre;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;
import org.junit.rules.TemporaryFolder;

/**
 * What of a start the phone has (StatusProvider's call start_needs): PLAY's extras of what it plays by PLAY's rules, every
 * other extra left, and the checks a start makes of the game files, the SCFA import, the map and the mods, fetching nothing.
 */
public class StartNeedsTest {
    private static final String UID = "e7846e9b-23a4-4b95-ae3a-fb69b289a585";
    private static final String GENERATED = "neroxis_map_generator_1.12.3_mzqw4ykjmfuwe_aiea";

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private static Map<String, Object> extras(Object... nameValue) {
        Map<String, Object> extras = new HashMap<>();
        for (int i = 0; i < nameValue.length; i += 2) {
            extras.put((String) nameValue[i], nameValue[i + 1]);
        }
        return extras;
    }

    private Storage storage(int... ready) throws IOException {
        Storage storage = new Storage(folder.getRoot());
        for (int version : ready) {
            GameFilesTest.makeReady(storage, version);
        }
        return storage;
    }

    private static void assertFailure(String message, ThrowingRunnable needs) {
        GameStart.Failure failure = assertThrows(GameStart.Failure.class, needs);
        assertEquals(message, GameStart.Code.ARGUMENTS, failure.code);
        assertEquals(message, failure.getMessage());
    }

    /** {@code version}'s entries of the packages that a download still gets, in PACKAGES' order, and its init file. */
    private static List<String> entries(int version, String... packages) {
        List<String> entries = new ArrayList<>();
        for (String name : packages) {
            entries.add("game/" + version + "/" + name + ".nx2");
        }
        entries.add("game/" + version + "/init_faf.lua");
        return entries;
    }

    @Test
    public void aStartWithoutExtrasAnswersForTheNewestReadyVersionWhichPlayWouldPlay() throws Exception {
        StartNeeds needs = StartNeeds.of(storage(3841, 3845), extras());

        assertEquals(3845, needs.version);
        assertTrue(needs.versionReady);
        assertEquals(Collections.emptyList(), needs.versionMissing);
        assertTrue("true without MAP", needs.mapReady);
        assertFalse(needs.mapGenerated);
        assertEquals(Collections.emptyList(), needs.modsMissing);
        assertFalse("no SCFA imported", needs.scfa);
    }

    @Test
    public void noReadyVersionIsVersion0WhoseFilesNoEntryNames() throws Exception {
        StartNeeds needs = StartNeeds.of(storage(), extras());

        assertEquals(0, needs.version);
        assertFalse(needs.versionReady);
        assertEquals(Collections.emptyList(), needs.versionMissing);
        StartNeeds zero = StartNeeds.of(storage(), extras(GameStart.EXTRA_GAME_VERSION, 0));
        assertEquals(0, zero.version);
        assertEquals(Collections.emptyList(), zero.versionMissing);
    }

    /** A version the phone has not got ready names what a download of it would still get, and its init file. */
    @Test
    public void aVersionNotReadyNamesThePackagesADownloadWouldGetAndItsInitFile() throws Exception {
        Storage storage = storage(3845);
        // What a download of 3846 that stopped left: a manifest of the packing and two whole packages.
        File dir = storage.game(3846);
        GameFiles.write(new File(dir, "manifest.json"), "{\"pack_format\": " + GameFiles.PACK_FORMAT + "}");
        GameFilesTest.touch(new File(dir, "gamedata/lua.nx2"));
        GameFilesTest.touch(new File(dir, "gamedata/units.nx2"));
        // An older packing's folder, which a download starts over.
        GameFiles.write(new File(storage.game(3790), "manifest.json"), "{\"pack_format\": 2}");
        GameFilesTest.touch(new File(storage.game(3790), "gamedata/lua.nx2"));

        StartNeeds partial = StartNeeds.of(storage, extras(GameStart.EXTRA_GAME_VERSION, 3846));
        assertEquals(3846, partial.version);
        assertFalse(partial.versionReady);
        assertEquals(entries(3846, "effects", "env", "etc", "loc", "meshes", "mods", "projectiles", "textures"),
            partial.versionMissing);

        List<String> every = entries(3790, GameFiles.PACKAGES.toArray(new String[0]));
        assertEquals(every, StartNeeds.of(storage, extras(GameStart.EXTRA_GAME_VERSION, 3790)).versionMissing);
        assertEquals("nothing on the phone", entries(3999, GameFiles.PACKAGES.toArray(new String[0])),
            StartNeeds.of(storage, extras(GameStart.EXTRA_GAME_VERSION, 3999)).versionMissing);
        StartNeeds ready = StartNeeds.of(storage, extras(GameStart.EXTRA_GAME_VERSION, 3845));
        assertTrue(ready.versionReady);
        assertEquals(Collections.emptyList(), ready.versionMissing);
    }

    @Test
    public void anotherFeaturedModsVersionIsNotReadyAndNoEntryNamesItsFiles() throws Exception {
        for (Object version : new Object[] {null, 3845, 3846}) {
            StartNeeds needs = StartNeeds.of(storage(3845), extras(GameStart.EXTRA_GAME_VERSION, version,
                Launch.EXTRA_FEATURED_MOD, "coop"));
            assertFalse(needs.versionReady);
            assertEquals(Collections.emptyList(), needs.versionMissing);
        }
        assertTrue(StartNeeds.of(storage(3845), extras(Launch.EXTRA_FEATURED_MOD, "faf")).versionReady);
    }

    @Test
    public void theScfaImportNeedsItsArchivesAndItsFonts() throws Exception {
        Storage storage = storage(3845);
        GameFilesTest.touch(new File(storage.scfa, "gamedata/units.scd"));
        assertFalse("no fonts", StartNeeds.of(storage, extras()).scfa);
        GameFilesTest.touch(new File(storage.scfa, "fonts/arial.ttf"));
        assertTrue(StartNeeds.of(storage, extras()).scfa);
    }

    /** A map is ready where a start takes it: the SCFA import or the game's vault, with its scenario, in any case. */
    @Test
    public void aMapIsReadyInTheScfaImportOrTheGamesVault() throws Exception {
        Storage storage = storage(3845);
        File vault = new File(GameReport.vault(storage), "maps");
        GameFiles.write(new File(vault, "SCMP_007/SCMP_007_scenario.lua"), "version = 3");
        GameFiles.write(new File(storage.scfa, "maps/X1MP_005/X1MP_005_scenario.lua"), "version = 3");
        // A folder without its scenario, as an unpacking whose process ended would leave none: not a map.
        GameFiles.write(new File(vault, "half.v0001/half.scmap"), "x");

        assertTrue(StartNeeds.of(storage, extras(Launch.EXTRA_MAP, "scmp_007")).mapReady);
        assertTrue(StartNeeds.of(storage, extras(Launch.EXTRA_MAP, "x1mp_005")).mapReady);
        for (String map : new String[] {"half.v0001", "desert_arena.v0002"}) {
            StartNeeds needs = StartNeeds.of(storage, extras(Launch.EXTRA_MAP, map));
            assertFalse(map, needs.mapReady);
            assertFalse(map, needs.mapGenerated);
        }
    }

    @Test
    public void aGeneratedMapSaysSoAndIsReadyOnceTheVaultHasIt() throws Exception {
        Storage storage = storage(3845);
        StartNeeds missing = StartNeeds.of(storage, extras(Launch.EXTRA_MAP, GENERATED));
        assertTrue(missing.mapGenerated);
        assertFalse(missing.mapReady);

        GameFiles.write(new File(GameReport.vault(storage), "maps/" + GENERATED + "/" + GENERATED + "_scenario.lua"), "x");
        StartNeeds there = StartNeeds.of(storage, extras(Launch.EXTRA_MAP, GENERATED));
        assertTrue(there.mapGenerated);
        assertTrue(there.mapReady);
    }

    @Test
    public void theModsMissingAreTheUidsTheGamesVaultHasNot() throws Exception {
        Storage storage = storage(3845);
        GameFiles.write(new File(GameReport.vault(storage), "mods/M28AI/mod_info.lua"), "uid = \"" + UID + "\"\n");

        StartNeeds needs = StartNeeds.of(storage, extras(Launch.EXTRA_MODS, new String[] {UID.toUpperCase(Locale.ROOT),
            "12345678-aaaa"}, Launch.EXTRA_MOD_FILES, new String[] {"m28ai.v0247.zip", "other.v0001.zip"}));

        assertEquals(Collections.singletonList("12345678-aaaa"), needs.modsMissing);
    }

    /** One builder serves PLAY and start_needs: the start's other extras, which PLAY checks, are left here. */
    @Test
    public void everyOtherExtraIsLeft() throws Exception {
        StartNeeds needs = StartNeeds.of(storage(3845), extras(Launch.EXTRA_TOKEN, 7, GameStart.EXTRA_LAUNCHER_ARGUMENTS,
            new String[] {"/hostgame", "x"}, Launch.EXTRA_REJOIN_PEERS, "junk", Launch.EXTRA_REJOIN_OFFER, "yes",
            Launch.EXTRA_PREFIX + "NOT_IN_THE_CONTRACT", true, "com.faforever.rustclient.TRACE", 7L, Launch.EXTRA_MAP, "scmp_007"));

        assertEquals(3845, needs.version);
        assertFalse(needs.mapReady);
    }

    @Test
    public void playsExtrasAreCheckedByPlaysRules() {
        assertFailure("GAME_VERSION has the type String, not int",
            () -> StartNeeds.of(storage(), extras(GameStart.EXTRA_GAME_VERSION, "3845")));
        assertFailure("FEATURED_MOD has the type String[], not String",
            () -> StartNeeds.of(storage(), extras(Launch.EXTRA_FEATURED_MOD, new String[] {"faf"})));
        assertFailure("MAP is \"SCMP_007\", not FAF's map folder name (1 to 64 of a-z, 0-9, _ . -, not . or ..; up to 128 for "
            + "a generated map, neroxis_map_generator_...)", () -> StartNeeds.of(storage(), extras(Launch.EXTRA_MAP, "SCMP_007")));
        assertFailure("MODS has the type String, not String[]", () -> StartNeeds.of(storage(), extras(Launch.EXTRA_MODS, UID)));
        assertFailure("MOD_FILES has 2 files for 1 MODS", () -> StartNeeds.of(storage(), extras(Launch.EXTRA_MODS,
            new String[] {UID}, Launch.EXTRA_MOD_FILES, new String[] {"a.zip", "b.zip"})));
    }
}
