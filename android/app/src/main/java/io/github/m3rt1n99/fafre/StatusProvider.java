package io.github.m3rt1n99.fafre;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Parcelable;
import android.os.SystemClock;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * The game's status for a launcher in another app, read-only: content://io.github.m3rt1n99.fafre.status/game_data and
 * /last_game (Status: their columns), the token a launcher's start carries (call "play_token", PlayTokens), the game's
 * logs for its problem report (call "game_logs", GameLogs), what of a start the phone has (call "start_needs", StartNeeds)
 * and its room (call "room"), and the files the launcher brings for a start (calls "files_begin", "files_commit" and
 * "files_drop", Inbox). Exported, as the FAF client is another app, and it answers allowed callers only (Callers): a
 * refused one gets the table's columns and no row, and no answer to a call. No change notifications: Android lets any app
 * that sees the provider observe its URIs, whatever a query would answer it, and each would tell it when the player plays;
 * the launcher queries when it needs to know. In the app's main process, where the jobs run and LaunchGameActivity spends
 * the tokens. A call from another app runs on a binder thread, its long work too.
 */
public final class StatusProvider extends ContentProvider {
    static final String AUTHORITY = "io.github.m3rt1n99.fafre.status";
    /** The call that gives an allowed launcher a token for its next start, in the answer's TOKEN. */
    static final String PLAY_TOKEN = "play_token";
    static final String TOKEN = "token";
    /**
     * The call that zips the game's logs for an allowed launcher (GameLogs) and grants it reading the zip, whose content URI
     * the answer has as URI, or else MESSAGE, why there is none.
     */
    static final String GAME_LOGS = "game_logs";
    static final String URI = "uri";
    static final String MESSAGE = "message";
    /** The call that says what of a start of PLAY's extras the phone has (StartNeeds). */
    static final String START_NEEDS = "start_needs";
    /** The call that says the room on the volume of the app's files: ALLOCATABLE, and the SPARE each write leaves. */
    static final String ROOM = "room";
    static final String ALLOCATABLE = "allocatable";
    static final String SPARE = "spare";
    /** The calls of the status provider; another one, files_finish among them for now, has a null answer. */
    private static final List<String> CALLS = Collections.unmodifiableList(Arrays.asList(PLAY_TOKEN, GAME_LOGS, START_NEEDS,
        ROOM, Inbox.FILES_BEGIN, Inbox.FILES_COMMIT, Inbox.FILES_DROP));

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        List<String> path = uri.getPathSegments();
        String table = path.size() == 1 ? path.get(0) : null;
        List<String> columns = Status.columns(table);
        if (columns == null) {
            return null;
        }
        Context context = getContext();
        MatrixCursor cursor = new MatrixCursor(columns.toArray(new String[0]));
        String caller = getCallingPackage();
        if (!Callers.allowed(context, caller)) {
            if (Status.GAME_DATA.equals(table) && Callers.replayClient(context, caller)) {
                long identity = Binder.clearCallingIdentity();
                try {
                    Object[] data = gameData(context);
                    MatrixCursor replay = new MatrixCursor(new String[] {"game_running", "game_versions"});
                    replay.addRow(new Object[] {data[columns.indexOf("game_running")], data[columns.indexOf("game_versions")]});
                    return replay;
                } finally {
                    Binder.restoreCallingIdentity(identity);
                }
            }
            return cursor;
        }
        Object[] row = Status.GAME_DATA.equals(table) ? gameData(context) : Status.lastGame(GameReport.current(context));
        if (row != null) {
            cursor.addRow(row);
        }
        return cursor;
    }

    /**
     * For an allowed caller: a token for its next start, as the provider, unlike the start, sees the app that asks; the
     * game's logs, zipped now, which it may read; what of a start the phone has, and its room; or a call of the inbox's.
     */
    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (!CALLS.contains(method)) {
            return null;
        }
        Context context = getContext();
        String caller = getCallingPackage();
        if (!Callers.allowed(context, caller)) {
            if (!Callers.replayClient(context, caller)) {
                return null;
            }
            if (GAME_LOGS.equals(method)) {
                long identity = Binder.clearCallingIdentity();
                try {
                    return gameLogs(context, caller);
                } finally {
                    Binder.restoreCallingIdentity(identity);
                }
            }
            if (PLAY_TOKEN.equals(method)) {
                Bundle answer = new Bundle();
                answer.putString(TOKEN, PlayTokens.REPLAYS.issue(SystemClock.elapsedRealtime()));
                return answer;
            }
            return null;
        }
        switch (method) {
            case PLAY_TOKEN:
                Bundle answer = new Bundle();
                answer.putString(TOKEN, PlayTokens.APP.issue(SystemClock.elapsedRealtime()));
                return answer;
            case GAME_LOGS:
                return gameLogs(context, caller);
            case START_NEEDS:
                return startNeeds(context, extras);
            case ROOM:
                return room(context);
            default:
                return files(context, caller, method, extras);
        }
    }

    private static synchronized Bundle gameLogs(Context context, String caller) {
        Bundle answer = new Bundle();
        try {
            Uri zip = ResultsProvider.gameLogs(GameLogs.write(context));
            context.grantUriPermission(caller, zip, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            answer.putParcelable(URI, zip);
        } catch (IOException e) {
            answer.putString(MESSAGE, "the game's logs could not be zipped: " + e.getMessage());
        }
        return answer;
    }

    private static Bundle startNeeds(Context context, Bundle extras) {
        StartNeeds needs;
        try {
            needs = StartNeeds.of(new Storage(context), LaunchGameActivity.extras(extras, "the call's extras"));
        } catch (GameStart.Failure e) {
            return failure(e.code.name(), e.getMessage(), e.bytesToFree);
        } catch (IOException e) {
            return storage(e);
        }
        Bundle answer = new Bundle();
        answer.putInt(StartNeeds.VERSION, needs.version);
        answer.putBoolean(StartNeeds.SCFA, needs.scfa);
        answer.putBoolean(StartNeeds.VERSION_READY, needs.versionReady);
        answer.putStringArray(StartNeeds.VERSION_MISSING, needs.versionMissing.toArray(new String[0]));
        answer.putBoolean(StartNeeds.MAP_READY, needs.mapReady);
        answer.putBoolean(StartNeeds.MAP_GENERATED, needs.mapGenerated);
        answer.putStringArray(StartNeeds.MODS_MISSING, needs.modsMissing.toArray(new String[0]));
        return answer;
    }

    /** What Android lets the app allocate where its files are (PhoneRoom), counted now, and the spare on top of each write. */
    private static Bundle room(Context context) {
        Bundle answer = new Bundle();
        try {
            answer.putLong(ALLOCATABLE, new PhoneRoom(context, new Storage(context)).allocatable());
        } catch (IOException e) {
            return storage(e);
        }
        answer.putLong(SPARE, Room.SPARE_BYTES);
        return answer;
    }

    /** files_begin, files_commit or files_drop (Inbox), whose grants go to {@code caller}. */
    private static Bundle files(Context context, String caller, String method, Bundle extras) {
        Bundle answer = new Bundle();
        try {
            Storage storage = new Storage(context);
            Inbox inbox = new Inbox(storage, new PhoneRoom(context, storage), grants(context, caller));
            Map<String, Object> given = LaunchGameActivity.extras(extras, "the call's extras");
            if (Inbox.FILES_BEGIN.equals(method)) {
                Inbox.Begun begun = inbox.begin(given);
                Parcelable[] uris = new Parcelable[begun.uris.length];
                for (int i = 0; i < uris.length; ++i) {
                    uris[i] = begun.uris[i] != null ? Uri.parse(begun.uris[i]) : null;
                }
                answer.putParcelableArray(Inbox.URIS, uris);
                answer.putLongArray(Inbox.OFFSETS, begun.offsets);
                answer.putStringArray(Inbox.SKIPPED, begun.skipped.toArray(new String[0]));
                answer.putStringArray(Inbox.UNWANTED, begun.unwanted.toArray(new String[0]));
                answer.putBoolean(Inbox.READY, begun.ready);
            } else if (Inbox.FILES_COMMIT.equals(method)) {
                answer.putBoolean(Inbox.ALREADY_READY, inbox.commit(given));
            } else {
                inbox.drop(given);
            }
        } catch (Inbox.Failure e) {
            Bundle failure = failure(e.code.name(), e.getMessage(), e.bytesToFree);
            if (e.code == Inbox.Code.SHORT) {
                failure.putLong(Inbox.OFFSET, e.offset);
            }
            return failure;
        } catch (GameStart.Failure e) {
            return failure(e.code.name(), e.getMessage(), e.bytesToFree);
        } catch (IOException e) {
            return storage(e);
        }
        return answer;
    }

    /** The parts' grants to {@code caller}, the app that began them, and their end for every app. */
    private static Inbox.Grants grants(Context context, String caller) {
        return new Inbox.Grants() {
            @Override
            public void grant(String uri) {
                context.grantUriPermission(caller, Uri.parse(uri), Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            }

            @Override
            public void revoke(String uri) {
                context.revokeUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            }
        };
    }

    /** A call's failure, as a start's result has it: its code and its line, and NO_ROOM's bytes to free. */
    private static Bundle failure(String code, String message, long bytesToFree) {
        Bundle answer = new Bundle();
        answer.putString(GameStart.RESULT_FAILURE, code);
        answer.putString(GameStart.RESULT_MESSAGE, message);
        if (GameStart.Code.NO_ROOM.name().equals(code)) {
            answer.putLong(GameStart.RESULT_BYTES_TO_FREE, bytesToFree);
        }
        return answer;
    }

    private static Bundle storage(IOException e) {
        return failure(GameStart.Code.STORAGE.name(), e.getMessage() != null ? e.getMessage() : e.toString(), 0);
    }

    private static Object[] gameData(Context context) {
        int archives = 0;
        int fonts = 0;
        int soundBanks = 0;
        int movies = 0;
        List<Integer> versions = Collections.emptyList();
        long inbox = 0;
        try {
            Storage storage = new Storage(context);
            archives = ScfaImport.archives(storage);
            fonts = ScfaImport.fonts(storage);
            soundBanks = ScfaImport.soundBanks(storage);
            movies = ScfaImport.movies(storage);
            versions = GameFiles.readyVersions(storage);
            inbox = Inbox.bytes(storage);
        } catch (IOException e) {
            // No shared storage: nothing of the game's data is there.
        }
        return Status.gameData(archives, fonts, soundBanks, movies, versions, NewestGameFiles.now().newest, TestState.running(),
            TestState.step(), ProcessExit.running(context, GameReport.PROCESS), BuildConfig.VERSION_CODE,
            BuildConfig.VERSION_NAME, BuildConfig.GIT_COMMIT, inbox);
    }

    @Override
    public String getType(Uri uri) {
        List<String> path = uri.getPathSegments();
        return path.size() == 1 && Status.columns(path.get(0)) != null
            ? "vnd.android.cursor.item/vnd." + AUTHORITY + "." + path.get(0) : null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read-only");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only");
    }
}
