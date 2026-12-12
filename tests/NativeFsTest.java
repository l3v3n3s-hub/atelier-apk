package com.atelier.app;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

/** NativeFs est du java.io pur : on le teste hors Android, sur un dossier temporaire. */
public final class NativeFsTest {

    private static int passed = 0;
    private static int failed = 0;

    private static void check(String name, boolean cond) {
        if (cond) {
            passed++;
            System.out.println("ok   " + name);
        } else {
            failed++;
            System.out.println("FAIL " + name);
        }
    }

    public static void main(String[] args) throws Exception {
        File tmp = Files.createTempDirectory("atelier-fs").toFile();
        try {
            check("normalize simple", "a/b/c".equals(NativeFs.normalize("./a//b/c")));
            check("normalize traverse", NativeFs.normalize("../x") == null);
            check("normalize interne traverse", NativeFs.normalize("a/../../x") == null);
            check("normalize vide", NativeFs.normalize("") == null);
            check("normalize null", NativeFs.normalize(null) == null);
            check("normalize backslash", "a/b".equals(NativeFs.normalize("a\\b")));

            NativeFs fs = new NativeFs(new File(tmp, "ws"));
            check("ecriture", fs.writeText("src/note.txt", "bonjour"));
            check("lecture", "bonjour".equals(fs.readText("src/note.txt", 100)));
            check("lecture tronquee", "bon".equals(fs.readText("src/note.txt", 3)));
            check("existe", fs.exists("src/note.txt"));
            check("absent", fs.readText("absent.txt", 10) == null);
            check("mkdir", fs.mkdir("vide"));
            check("dossier existe", fs.exists("vide"));

            String list = fs.list();
            check("liste contient le fichier", list.contains("\"path\":\"src/note.txt\""));
            check("liste contient le dossier", list.contains("\"path\":\"vide\""));
            check("liste non tronquee", list.contains("\"truncated\":false"));
            check("json echappe", NativeFs.jsonString("a\"b\n").equals("\"a\\\"b\\n\""));

            check("traversee ecriture refusee", !fs.writeText("../evil.txt", "x"));
            check("traversee lecture refusee", fs.readText("../evil.txt", 10) == null);

            check("suppression fichier", fs.remove("src/note.txt") && !fs.exists("src/note.txt"));
            check("suppression dossier vide", fs.remove("vide"));
            fs.writeText("plein/a.txt", "a");
            check("dossier non vide conserve", !fs.remove("plein") && fs.exists("plein/a.txt"));

            char[] chars = new char[NativeFs.MAX_WRITE_BYTES + 1];
            Arrays.fill(chars, 'a');
            check("ecriture trop grosse refusee", !fs.writeText("gros.txt", new String(chars)));

            check("nom download simple", "x.json".equals(NativeFs.safeDownloadName("a/b/x.json")));
            check("nom download vide", "atelier.bin".equals(NativeFs.safeDownloadName("  ")));
            check("nom download nettoye", "ab.txt".equals(NativeFs.safeDownloadName("a\u0001b.txt")));

            NativeFs seed = new NativeFs(new File(tmp, "seed"));
            check("seed ecrit", seed.seedWelcomeIfEmpty());
            check("seed une seule fois", !seed.seedWelcomeIfEmpty());
            check("seed lisible", seed.readText("bienvenue.md", 40).startsWith("# Atelier"));

            File outside = new File(tmp, "outside");
            outside.mkdirs();
            Files.write(new File(outside, "secret.txt").toPath(),
                    "x".getBytes(StandardCharsets.UTF_8));
            File ws2 = new File(tmp, "ws2");
            ws2.mkdirs();
            try {
                Files.createSymbolicLink(new File(ws2, "lien").toPath(), outside.toPath());
                NativeFs linked = new NativeFs(ws2);
                check("symlink non suivi", !linked.list().contains("secret.txt"));
            } catch (Exception e) {
                System.out.println("skip symlink (" + e.getMessage() + ")");
            }
        } finally {
            deleteTree(tmp);
        }

        System.out.println(passed + " ok, " + failed + " echec(s)");
        if (failed > 0) System.exit(1);
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteTree(c);
        }
        f.delete();
    }
}
