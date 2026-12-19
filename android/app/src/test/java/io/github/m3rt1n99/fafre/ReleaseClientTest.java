package io.github.m3rt1n99.fafre;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

public class ReleaseClientTest {
    @Test
    public void releaseKeyIsForOnePackageAndOnlyForReplays() {
        Callers.Signatures release = new Callers.Signatures() {
            @Override public boolean hasSigningCertificate(String name, byte[] hash) {
                return Callers.RELEASE.equals(Callers.hex(hash));
            }

            @Override public byte[][] signatures(String name) { return null; }
        };
        assertTrue(Callers.replayClient(Callers.CLIENT, 35, release));
        assertFalse(Callers.allowed(Callers.CLIENT, 35, release));
        assertFalse(Callers.replayClient("other", 35, release));
        assertFalse(Callers.replayClient(null, 35, release));
        assertFalse(Callers.replayClient(Callers.CLIENT, 26, release));
    }

    @Test
    public void onlyOneFileOrLiveReplay() throws GameStart.Failure {
        Map<String, Object> extras = new HashMap<>();
        extras.put(GameStart.EXTRA_GAME_VERSION, 3841);
        extras.put(Launch.EXTRA_MAP, "scmp_009");
        String provider = Callers.CLIENT + ".fileprovider";
        assertTrue(Launch.replayOnly(extras, provider));
        assertFalse(Launch.replayOnly(extras, "different.provider"));
        assertFalse(Launch.replayOnly(extras, null));
        extras.put(GameStart.EXTRA_LAUNCHER_ARGUMENTS, new String[]{"/replay", "gpgnet://127.0.0.1:5000/123/x.SCFAreplay"});
        assertTrue(Launch.replayOnly(extras, null));
        Launch.check(extras, false, null, null, false, null);
        assertFalse(Launch.replayOnly(extras, provider));
        extras.put(Launch.EXTRA_REJOIN_OFFER, "offer");
        assertFalse(Launch.replayOnly(extras, null));
        extras.remove(Launch.EXTRA_REJOIN_OFFER);
        extras.put(GameStart.EXTRA_LAUNCHER_ARGUMENTS, new String[]{"/gpgnet", "127.0.0.1:5000"});
        assertFalse(Launch.replayOnly(extras, null));
        assertFalse(Launch.replayOnly(extras, provider));
    }
}
