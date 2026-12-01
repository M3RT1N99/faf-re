package io.github.m3rt1n99.fafre;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * The FAF client's inbox (android/README.md, The files): content://io.github.m3rt1n99.fafre.inbox/&lt;kind&gt;/&lt;id&gt;, the
 * part of the entry whose record has that id (Inbox), which the client writes through the descriptor, with no second copy:
 * "wa" goes on at the part's end, the offset its begin answered, and "wt" starts it over; nothing reads. Not exported:
 * access is by the write grant of the status provider's files_begin, which the entry's commit or a drop of its part takes
 * back, and for an allowed app alone (Callers). In the status provider's process, whose calls keep the records.
 */
public final class InboxProvider extends ContentProvider {
    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"wa".equals(mode) && !"wt".equals(mode)) {
            throw new FileNotFoundException("an inbox's part opens with \"wa\" or \"wt\" alone, not \"" + mode + "\"");
        }
        Context context = getContext();
        if (!Callers.allowed(context, getCallingPackage())) {
            throw new SecurityException("the inbox's parts are for the apps the game allows");
        }
        try {
            return Inbox.open(new Storage(context), uri.getPathSegments(),
                part -> ParcelFileDescriptor.open(part, ParcelFileDescriptor.parseMode(mode)));
        } catch (FileNotFoundException e) {
            throw e;
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }
}
