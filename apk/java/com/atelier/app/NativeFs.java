package com.atelier.app;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Espace de travail de l'app : un dossier prive, lu et ecrit par la page via
 * {@link MainActivity.Bridge}. Aucune permission de stockage n'est demandee.
 *
 * Toute la logique est du java.io pur : elle est testee sur la JVM par
 * tests/NativeFsTest.java, sans Android. Les garde-fous sont ici et pas dans
 * la page : un chemin qui remonte (..) est refuse meme si le JS est modifie.
 */
public final class NativeFs {

    public static final int MAX_FILES = 1500;
    public static final int MAX_DEPTH = 10;
    public static final int MAX_WRITE_BYTES = 8 * 1024 * 1024;
    private static final int MAX_READ_BYTES = 8 * 1024 * 1024;

    private static final Set<String> SKIP_DIRS = new HashSet<String>(Arrays.asList(
            "node_modules", ".git", ".cache", ".hg", ".svn", "__pycache__"));

    private final File root;

    public NativeFs(File root) {
        this.root = root;
        if (!root.isDirectory()) root.mkdirs();
    }

    public File root() {
        return root;
    }

    /**
     * Normalise un chemin relatif. Retourne null si vide, absolu, ou s'il
     * contient un segment "..". Les separateurs Windows sont acceptes.
     */
    public static String normalize(String path) {
        if (path == null) return null;
        String p = path.replace('\\', '/').trim();
        while (p.startsWith("/")) p = p.substring(1);
        if (p.isEmpty() || p.indexOf('\0') >= 0) return null;
        String[] parts = p.split("/");
        List<String> out = new ArrayList<String>();
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) return null;
            out.add(part);
        }
        if (out.isEmpty()) return null;
        StringBuilder b = new StringBuilder();
        for (String part : out) {
            if (b.length() > 0) b.append('/');
            b.append(part);
        }
        return b.toString();
    }

    /** Resout un chemin relatif sous la racine, ou null s'il en sort. */
    private File resolve(String path) {
        String p = normalize(path);
        if (p == null) return null;
        try {
            File f = new File(root, p);
            String base = root.getCanonicalPath();
            String target = f.getCanonicalPath();
            if (!target.startsWith(base + File.separator)) return null;
            return f;
        } catch (IOException e) {
            return null;
        }
    }

    private boolean inside(File f) {
        try {
            String base = root.getCanonicalPath();
            String target = f.getCanonicalPath();
            return target.startsWith(base + File.separator);
        } catch (IOException e) {
            return false;
        }
    }

    private static final class Entry {
        final String path;
        final boolean dir;
        final long size;
        final long mtime;

        Entry(String path, boolean dir, long size, long mtime) {
            this.path = path;
            this.dir = dir;
            this.size = size;
            this.mtime = mtime;
        }
    }

    private static final Comparator<Entry> BY_PATH = new Comparator<Entry>() {
        public int compare(Entry a, Entry b) {
            return a.path.compareTo(b.path);
        }
    };

    /** Liste JSON : { files:[{path,size,mtime}], dirs:[...], truncated } */
    public String list() {
        List<Entry> out = new ArrayList<Entry>();
        boolean[] truncated = new boolean[] { false };
        walk(root, "", 0, out, truncated);
        Collections.sort(out, BY_PATH);
        StringBuilder b = new StringBuilder(256);
        b.append("{\"files\":[");
        boolean first = true;
        for (Entry e : out) {
            if (e.dir) continue;
            if (!first) b.append(',');
            first = false;
            b.append("{\"path\":").append(jsonString(e.path))
                    .append(",\"size\":").append(e.size)
                    .append(",\"mtime\":").append(e.mtime).append('}');
        }
        b.append("],\"dirs\":[");
        first = true;
        for (Entry e : out) {
            if (!e.dir) continue;
            if (!first) b.append(',');
            first = false;
            b.append("{\"path\":").append(jsonString(e.path))
                    .append(",\"mtime\":").append(e.mtime).append('}');
        }
        b.append("],\"truncated\":").append(truncated[0]).append('}');
        return b.toString();
    }

    private void walk(File dir, String prefix, int depth, List<Entry> out, boolean[] truncated) {
        if (depth > MAX_DEPTH) {
            truncated[0] = true;
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) return;
        Arrays.sort(children, new Comparator<File>() {
            public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });
        for (File child : children) {
            if (out.size() >= MAX_FILES) {
                truncated[0] = true;
                return;
            }
            String name = child.getName();
            String path = prefix.isEmpty() ? name : prefix + "/" + name;
            if (child.isDirectory()) {
                if (SKIP_DIRS.contains(name)) continue;
                if (!inside(child)) {
                    truncated[0] = true;
                    continue;
                }
                out.add(new Entry(path, true, 0, child.lastModified()));
                walk(child, path, depth + 1, out, truncated);
            } else if (child.isFile()) {
                out.add(new Entry(path, false, child.length(), child.lastModified()));
            }
        }
    }

    public boolean exists(String path) {
        File f = resolve(path);
        return f != null && f.exists();
    }

    /** Contenu texte, tronque a max caracteres, ou null si absent/illisible. */
    public String readText(String path, int max) {
        File f = resolve(path);
        if (f == null || !f.isFile()) return null;
        int limit = max <= 0 ? 400 * 1024 : Math.min(max, MAX_READ_BYTES);
        long cap = Math.min(f.length(), Math.max((long) limit * 4L, 4096L));
        if (cap > MAX_READ_BYTES) cap = MAX_READ_BYTES;
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            while (out.size() < cap) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, cap - out.size()));
                if (n < 0) break;
                out.write(buf, 0, n);
            }
            String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
            return text.length() > limit ? text.substring(0, limit) : text;
        } catch (IOException e) {
            return null;
        } finally {
            closeQuietly(in);
        }
    }

    public boolean writeText(String path, String text) {
        File f = resolve(path);
        if (f == null) return false;
        String content = text == null ? "" : text;
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_WRITE_BYTES) return false;
        File parent = f.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return false;
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(f);
            out.write(bytes);
            out.flush();
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            closeQuietly(out);
        }
    }

    public boolean mkdir(String path) {
        File f = resolve(path);
        return f != null && (f.isDirectory() || f.mkdirs());
    }

    /** Supprime un fichier ou un dossier vide. Ne detruit jamais un sous-arbre. */
    public boolean remove(String path) {
        File f = resolve(path);
        if (f == null || !f.exists()) return false;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null && children.length > 0) return false;
        }
        return f.delete();
    }

    /** Un fichier de bienvenue, uniquement si l'espace est encore vide. */
    public boolean seedWelcomeIfEmpty() {
        File[] children = root.listFiles();
        if (children != null && children.length > 0) return false;
        String text = "# Atelier\n\n"
                + "Cet espace t'appartient. L'agent y lit, ecrit et cherche ; les fichiers\n"
                + "listes dans le panneau **Fichiers** sont ceux de ce dossier.\n\n"
                + "## Brancher un modele\n\n"
                + "Ouvre **Reglages > Serveur & modele**, mets l'adresse d'un serveur\n"
                + "OpenAI-compatible (LM Studio, Ollama, llama.cpp...) puis son modele.\n"
                + "L'app passe par un proxy local : inutile d'activer CORS sur le serveur.\n\n"
                + "## Exports\n\n"
                + "Les exports de configuration et d'index atterrissent dans\n"
                + "`Download/Atelier/`, lisibles depuis le gestionnaire de fichiers.\n";
        return writeText("bienvenue.md", text);
    }

    /**
     * Nom sur pour Downloads : pas de separateur, pas de controle, taille bornee.
     * Teste sur JVM, utilise par le pont de telechargement.
     */
    public static String safeDownloadName(String name) {
        if (name == null) return "atelier.bin";
        String n = name.replace('\\', '/');
        int slash = n.lastIndexOf('/');
        if (slash >= 0) n = n.substring(slash + 1);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (c >= 0x20 && c != 0x7f) b.append(c);
        }
        n = b.toString().trim();
        if (n.isEmpty() || n.equals(".") || n.equals("..")) n = "atelier.bin";
        if (n.length() > 120) {
            int dot = n.lastIndexOf('.');
            String ext = dot >= 0 && n.length() - dot <= 12 ? n.substring(dot) : "";
            n = n.substring(0, Math.min(n.length(), 120 - ext.length())) + ext;
        }
        return n;
    }

    public static String jsonString(String s) {
        if (s == null) return "null";
        StringBuilder b = new StringBuilder(s.length() + 2);
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\b': b.append("\\b"); break;
                case '\f': b.append("\\f"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        String hex = Integer.toHexString(c);
                        b.append("\\u");
                        for (int k = hex.length(); k < 4; k++) b.append('0');
                        b.append(hex);
                    } else {
                        b.append(c);
                    }
            }
        }
        return b.append('"').toString();
    }

    static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
            // rien a faire
        }
    }
}
