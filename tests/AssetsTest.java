package com.atelier.app;

/** Routage des assets et MIME : pur, sans Android a l'execution. */
public final class AssetsTest {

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

    public static void main(String[] args) {
        check("index explicite", "index.html".equals(MainActivity.assetPathFor("/assets/index.html")));
        check("racine assets", "index.html".equals(MainActivity.assetPathFor("/assets/")));
        check("racine nue", "index.html".equals(MainActivity.assetPathFor("/")));
        check("assets nu", "index.html".equals(MainActivity.assetPathFor("/assets")));
        check("script js", "js/core.js".equals(MainActivity.assetPathFor("/assets/js/core.js")));
        check("selftest natif", "native/selftest.js".equals(MainActivity.assetPathFor("/assets/native/selftest.js")));
        check("traversal refuse", MainActivity.assetPathFor("/assets/../secret") == null);
        check("traversal encode refuse", MainActivity.assetPathFor("/assets/%2e%2e/secret") == null);
        check("hors assets refuse", MainActivity.assetPathFor("/autre/x.js") == null);
        check("mime html", "text/html".equals(MainActivity.mime("index.html")));
        check("mime js", "text/javascript".equals(MainActivity.mime("js/ui.js")));
        check("mime css", "text/css".equals(MainActivity.mime("style.css")));
        check("mime inconnu", "application/octet-stream".equals(MainActivity.mime("x.bin")));
        check("mime sans extension", "application/octet-stream".equals(MainActivity.mime("LICENSE")));

        System.out.println(passed + " ok, " + failed + " echec(s)");
        if (failed > 0) System.exit(1);
    }
}
