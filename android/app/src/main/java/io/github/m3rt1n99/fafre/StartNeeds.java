package io.github.m3rt1n99.fafre;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * What of a start the phone has (StatusProvider's call start_needs, android/README.md, What a start needs): PLAY's extras of
 * what it plays, by PLAY's rules (Launch), while every other extra is left, so that one builder serves PLAY and this; then
 * the checks a start makes, and nothing fetched. No Android in here, for the tests.
 */
final class StartNeeds {
    // The answer's names.
    static final String VERSION = "version";
    static final String SCFA = "scfa";
    static final String VERSION_READY = "version_ready";
    static final String VERSION_MISSING = "version_missing";
    static final String MAP_READY = "map_ready";
    static final String MAP_GENERATED = "map_generated";
    static final String MODS_MISSING = "mods_missing";

    /** The version it answers for: GAME_VERSION, or without it the newest ready one, which PLAY would play; 0 for none. */
    final int version;
    /** The SCFA import has its archives and its fonts. */
    final boolean scfa;
    /** The version's files are ready; false for a featured mod other than faf. */
    final boolean versionReady;
    /**
     * The version's entries the phone has not got, as the FAF client's files name them (game/3841/lua.nx2): the packages a
     * download of the version would get, and its init file; none for a ready version, version 0 or another featured mod.
     */
    final List<String> versionMissing;
    /** The SCFA import or the game's vault has MAP, with its scenario; true without MAP. */
    final boolean mapReady;
    /** MAP is a generated map (neroxis_map_generator_...), which FAF's map vault has none of. */
    final boolean mapGenerated;
    /** The uids of MODS that the game's vault has not got. */
    final List<String> modsMissing;

    private StartNeeds(int version, boolean scfa, boolean versionReady, List<String> versionMissing, boolean mapReady,
            boolean mapGenerated, List<String> modsMissing) {
        this.version = version;
        this.scfa = scfa;
        this.versionReady = versionReady;
        this.versionMissing = Collections.unmodifiableList(versionMissing);
        this.mapReady = mapReady;
        this.mapGenerated = mapGenerated;
        this.modsMissing = Collections.unmodifiableList(modsMissing);
    }

    /**
     * For a start of {@code extras}, as the call has them: ARGUMENTS for one of PLAY's that is not what PLAY takes; an
     * IOException where the phone's files cannot be read.
     */
    static StartNeeds of(Storage storage, Map<String, ?> extras) throws GameStart.Failure, IOException {
        Integer asked = Launch.version(extras.get(GameStart.EXTRA_GAME_VERSION));
        String featured = Launch.featuredMod(extras.get(Launch.EXTRA_FEATURED_MOD));
        String map = Launch.map(extras.get(Launch.EXTRA_MAP));
        String[] mods = Launch.mods(extras.get(Launch.EXTRA_MODS));
        // Checked as PLAY checks them; what the phone has of a mod its uid says.
        Launch.modFiles(extras.get(Launch.EXTRA_MOD_FILES), mods);
        int version = asked != null ? asked : newestReady(storage);
        boolean faf = featured == null || Launch.FAF.equals(featured);
        boolean ready = faf && GameFiles.ready(storage, version);
        List<String> missing = new ArrayList<>();
        if (faf && version >= 1 && !ready) {
            for (String name : GameFiles.unfetched(storage.game(version))) {
                missing.add("game/" + version + "/" + name + ".nx2");
            }
            missing.add("game/" + version + "/init_faf.lua");
        }
        File vault = GameReport.vault(storage);
        List<String> modsMissing = new ArrayList<>();
        for (String uid : mods) {
            if (Vault.modWithUid(new File(vault, "mods"), uid) == null) {
                modsMissing.add(uid);
            }
        }
        return new StartNeeds(version, ScfaImport.archives(storage) > 0 && ScfaImport.fonts(storage) > 0, ready, missing,
            map == null || Vault.hasMap(storage, new File(vault, "maps"), map), map != null && Vault.generatedMap(map),
            modsMissing);
    }

    private static int newestReady(Storage storage) {
        List<Integer> ready = GameFiles.readyVersions(storage);
        return ready.isEmpty() ? 0 : ready.get(ready.size() - 1);
    }
}
