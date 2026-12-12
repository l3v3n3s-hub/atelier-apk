package com.atelier.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.OutputStream;

/**
 * Ecriture dans Download/Atelier partage.
 *
 * Pourquoi MediaStore et pas getExternalFilesDir() : Termux ne peut pas lire
 * /sdcard/Android/data/, alors que Download/ est lisible par le gestionnaire
 * de fichiers. Depuis l'API 29 (minSdk de cet APK), aucune permission n'est
 * requise pour insérer dans MediaStore.Downloads.
 *
 * Le fichier est créé IS_PENDING=1 puis publié : jamais de version partielle
 * visible. Un fichier du même nom dans le même dossier est remplacé, sinon
 * MediaStore suffixe (1), (2) et le chemin annoncé ne correspond plus.
 */
public final class Downloads {

    private static final String RELATIVE_PATH = Environment.DIRECTORY_DOWNLOADS + "/Atelier/";

    private Downloads() {
    }

    public static boolean write(Context ctx, String name, String mime, byte[] content) {
        Uri uri = null;
        try {
            ContentResolver cr = ctx.getContentResolver();
            cr.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    MediaStore.Downloads.DISPLAY_NAME + "=? AND "
                            + MediaStore.Downloads.RELATIVE_PATH + "=?",
                    new String[] { name, RELATIVE_PATH });
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, name);
            values.put(MediaStore.Downloads.MIME_TYPE, mime);
            values.put(MediaStore.Downloads.RELATIVE_PATH, RELATIVE_PATH);
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) return false;
            OutputStream os = cr.openOutputStream(uri, "w");
            if (os == null) return false;
            try {
                os.write(content);
                os.flush();
            } finally {
                os.close();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Downloads.IS_PENDING, 0);
            cr.update(uri, done, null, null);
            return true;
        } catch (Throwable t) {
            if (uri != null) {
                try {
                    ctx.getContentResolver().delete(uri, null, null);
                } catch (Throwable ignored) {
                    // rien a faire
                }
            }
            return false;
        }
    }
}
