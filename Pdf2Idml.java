import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.zip.*;
import javax.imageio.ImageIO;

/**
 * Pdf2Idml - convertit un PDF en IDML (InDesign) avec le JDK seul, sans aucune bibliotheque.
 *
 * Utilisation (Java 11+) :   java Pdf2Idml.java document.pdf [sortie.idml] [--exact]
 *
 *   --exact : conserve les retours a la ligne du PDF (retour de ligne force a chaque ligne)
 *             au lieu de reconstituer des paragraphes qui se reflowent.
 *
 * Optionnel : un fichier "fontmap.properties" dans le dossier courant pour forcer la
 * correspondance des polices :   NomPolicePDF = Famille|Style     (ex. Arial-BoldMT = Arial|Bold)
 */
public class Pdf2Idml {

    // =====================================================================
    //  Modele d'objets PDF
    // =====================================================================
    static final class Name { final String v; Name(String v) { this.v = v; } }
    static final class Ref { final int n; Ref(int n) { this.n = n; } }
    static final class Str { final byte[] b; Str(byte[] b) { this.b = b; } }
    static final class Op { final String s; Op(String s) { this.s = s; } }
    static final class Dict extends LinkedHashMap<String, Object> { }
    static final class PStream { Dict d; byte[] raw; }
    static final Object EOF = new Object();
    static final Object NULL = new Object();

    static final class Lexer {
        final byte[] a; int p;
        Lexer(byte[] a, int p) { this.a = a; this.p = p; }
        static boolean ws(int c) { return c == 0 || c == 9 || c == 10 || c == 12 || c == 13 || c == 32; }
        static boolean delim(int c) {
            return c == '(' || c == ')' || c == '<' || c == '>' || c == '[' || c == ']' || c == '{' || c == '}' || c == '/' || c == '%';
        }
        void skipWs() {
            while (p < a.length) {
                int c = a[p] & 255;
                if (ws(c)) p++;
                else if (c == '%') { while (p < a.length && a[p] != 10 && a[p] != 13) p++; }
                else break;
            }
        }
        String token() {
            int s = p;
            while (p < a.length && !ws(a[p] & 255) && !delim(a[p] & 255)) p++;
            return new String(a, s, p - s, StandardCharsets.ISO_8859_1);
        }
        Object next(boolean allowRef) {
            skipWs();
            if (p >= a.length) return EOF;
            int c = a[p] & 255;
            if (c == '/') {
                p++;
                String t = token();
                if (t.indexOf('#') >= 0) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < t.length(); i++) {
                        char ch = t.charAt(i);
                        if (ch == '#' && i + 2 < t.length() + 0 && i + 2 <= t.length() - 0) {
                            try { sb.append((char) Integer.parseInt(t.substring(i + 1, i + 3), 16)); i += 2; continue; }
                            catch (Exception e) { /* garde tel quel */ }
                        }
                        sb.append(ch);
                    }
                    t = sb.toString();
                }
                return new Name(t);
            }
            if (c == '(') return literal();
            if (c == '<') {
                if (p + 1 < a.length && a[p + 1] == '<') {
                    p += 2;
                    Dict d = new Dict();
                    while (true) {
                        skipWs();
                        if (p >= a.length) break;
                        if (a[p] == '>' && p + 1 < a.length && a[p + 1] == '>') { p += 2; break; }
                        Object k = next(false);
                        if (k == EOF) break;
                        if (!(k instanceof Name)) continue;
                        Object v = next(true);
                        if (v == EOF) break;
                        d.put(((Name) k).v, v);
                    }
                    return d;
                }
                p++;
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                int hi = -1;
                while (p < a.length && a[p] != '>') {
                    int h = Character.digit(a[p] & 255, 16);
                    if (h >= 0) { if (hi < 0) hi = h; else { bo.write(hi * 16 + h); hi = -1; } }
                    p++;
                }
                if (hi >= 0) bo.write(hi * 16);
                p++;
                return new Str(bo.toByteArray());
            }
            if (c == '[') {
                p++;
                List<Object> l = new ArrayList<>();
                while (true) {
                    skipWs();
                    if (p >= a.length) break;
                    if (a[p] == ']') { p++; break; }
                    Object v = next(true);
                    if (v == EOF) break;
                    l.add(v);
                }
                return l;
            }
            if (c == ']' || c == '>' || c == ')' || c == '{' || c == '}') { p++; return new Op(String.valueOf((char) c)); }
            if ((c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.') {
                int s0 = p;
                String t = token();
                double v;
                try { v = Double.parseDouble(t); } catch (Exception e) { v = 0; }
                boolean isInt = t.matches("\\d+");
                if (allowRef && isInt) {
                    int save = p;
                    skipWs();
                    int s2 = p;
                    while (p < a.length && a[p] >= '0' && a[p] <= '9') p++;
                    if (p > s2) {
                        skipWs();
                        if (p < a.length && a[p] == 'R' && (p + 1 >= a.length || ws(a[p + 1] & 255) || delim(a[p + 1] & 255))) {
                            p++;
                            return new Ref((int) v);
                        }
                    }
                    p = save;
                }
                return Double.valueOf(v);
            }
            String t = token();
            if (t.isEmpty()) { p++; return new Op(""); }
            if (t.equals("true")) return Boolean.TRUE;
            if (t.equals("false")) return Boolean.FALSE;
            if (t.equals("null")) return NULL;
            return new Op(t);
        }
        Str literal() {
            p++;
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            int depth = 1;
            while (p < a.length) {
                int c = a[p++] & 255;
                if (c == '\\' && p < a.length) {
                    int n = a[p++] & 255;
                    switch (n) {
                        case 'n': bo.write(10); break;
                        case 'r': bo.write(13); break;
                        case 't': bo.write(9); break;
                        case 'b': bo.write(8); break;
                        case 'f': bo.write(12); break;
                        case 13: if (p < a.length && a[p] == 10) p++; break;
                        case 10: break;
                        default:
                            if (n >= '0' && n <= '7') {
                                int v = n - '0';
                                for (int i = 0; i < 2 && p < a.length && a[p] >= '0' && a[p] <= '7'; i++) v = v * 8 + (a[p++] - '0');
                                bo.write(v & 255);
                            } else bo.write(n);
                    }
                } else if (c == '(') { depth++; bo.write(c); }
                else if (c == ')') { if (--depth == 0) break; bo.write(c); }
                else bo.write(c);
            }
            return new Str(bo.toByteArray());
        }
    }

    // =====================================================================
    //  Lecture du fichier PDF
    // =====================================================================
    static final class Decoded { byte[] data; String stop; }

    static final class Pdf {
        final byte[] data;
        final Map<Integer, Object> objs = new HashMap<>();

        Pdf(byte[] data) throws IOException {
            this.data = data;
            String s = new String(data, StandardCharsets.ISO_8859_1);
            int tail = Math.max(0, s.length() - 8192);
            if (s.indexOf("/Encrypt", tail) >= 0)
                throw new IOException("PDF chiffre/protege : non pris en charge (enleve d'abord la protection).");
            Pattern pat = Pattern.compile("(?:^|[\\r\\n])\\s*(\\d+)\\s+(\\d+)\\s+obj\\b");
            Matcher m = pat.matcher(s);
            int pos = 0;
            while (m.find(pos)) {
                int num = Integer.parseInt(m.group(1));
                int off = m.end();
                pos = off;
                try {
                    Lexer lx = new Lexer(data, off);
                    Object o = lx.next(true);
                    if (o instanceof Dict) {
                        lx.skipWs();
                        if (lx.p + 6 <= data.length && s.startsWith("stream", lx.p)) {
                            int q = lx.p + 6;
                            if (q < data.length && data[q] == 13) q++;
                            if (q < data.length && data[q] == 10) q++;
                            int end = s.indexOf("endstream", q);
                            if (end < 0) end = data.length;
                            int e2 = end;
                            if (e2 > q && data[e2 - 1] == 10) e2--;
                            if (e2 > q && data[e2 - 1] == 13) e2--;
                            PStream ps = new PStream();
                            ps.d = (Dict) o;
                            ps.raw = Arrays.copyOfRange(data, q, e2);
                            o = ps;
                            pos = Math.max(pos, end);
                        }
                    }
                    objs.put(num, o);
                } catch (RuntimeException e) { /* objet illisible : on ignore */ }
            }
            // flux d'objets (PDF 1.5+)
            for (Object o : new ArrayList<>(objs.values())) {
                if (!(o instanceof PStream)) continue;
                PStream st = (PStream) o;
                if (!"ObjStm".equals(nm(st.d.get("Type")))) continue;
                try {
                    Decoded dc = decode(st);
                    if (dc == null) continue;
                    int n = (int) num(st.d.get("N"), 0), first = (int) num(st.d.get("First"), 0);
                    Lexer h = new Lexer(dc.data, 0);
                    int[] nums = new int[n], offs = new int[n];
                    for (int i = 0; i < n; i++) {
                        nums[i] = (int) num(h.next(false), 0);
                        offs[i] = (int) num(h.next(false), 0);
                    }
                    for (int i = 0; i < n; i++) {
                        Object v = new Lexer(dc.data, first + offs[i]).next(true);
                        if (!objs.containsKey(nums[i])) objs.put(nums[i], v);
                    }
                } catch (RuntimeException e) { /* ignore */ }
            }
        }

        Object r(Object o) {
            int guard = 0;
            while (o instanceof Ref && guard++ < 20) o = objs.get(((Ref) o).n);
            return o == NULL ? null : o;
        }
        Dict d(Object o) {
            o = r(o);
            if (o instanceof Dict) return (Dict) o;
            if (o instanceof PStream) return ((PStream) o).d;
            return null;
        }
        @SuppressWarnings("unchecked")
        List<Object> arr(Object o) { o = r(o); return o instanceof List ? (List<Object>) o : null; }
        static String nm(Object o) { return o instanceof Name ? ((Name) o).v : null; }
        double num(Object o, double def) { o = r(o); return o instanceof Double ? (Double) o : def; }

        List<Dict> pages() {
            Dict cat = null;
            for (Object o : objs.values())
                if (o instanceof Dict && "Catalog".equals(nm(((Dict) o).get("Type")))) cat = (Dict) o;
            List<Dict> out = new ArrayList<>();
            if (cat == null) return out;
            walk(d(cat.get("Pages")), new Dict(), out, 0);
            return out;
        }
        static final String[] INH = {"Resources", "MediaBox", "CropBox", "Rotate"};
        void walk(Dict node, Dict inh, List<Dict> out, int depth) {
            if (node == null || depth > 30) return;
            Dict cur = new Dict();
            cur.putAll(inh);
            for (String k : INH) if (node.containsKey(k)) cur.put(k, node.get(k));
            List<Object> kids = arr(node.get("Kids"));
            if (kids != null) {
                for (Object k : kids) walk(d(k), cur, out, depth + 1);
            } else {
                Dict pg = new Dict();
                pg.putAll(node);
                for (String k : INH) if (!pg.containsKey(k) && cur.containsKey(k)) pg.put(k, cur.get(k));
                out.add(pg);
            }
        }

        Decoded decode(PStream st) {
            Object f = r(st.d.get("Filter"));
            Object pm = r(st.d.get("DecodeParms"));
            if (pm == null) pm = r(st.d.get("DP"));
            if (f == null) f = r(st.d.get("F"));
            List<Object> fl = new ArrayList<>(), pl = new ArrayList<>();
            if (f instanceof Name) { fl.add(f); pl.add(pm); }
            else if (f instanceof List) {
                for (Object x : arr(f)) fl.add(r(x));
                List<Object> pa = pm instanceof List ? arr(pm) : null;
                for (int i = 0; i < fl.size(); i++) pl.add(pa != null && i < pa.size() ? r(pa.get(i)) : null);
            }
            byte[] cur = st.raw;
            Decoded res = new Decoded();
            for (int i = 0; i < fl.size(); i++) {
                String n = nm(fl.get(i));
                Dict parms = pl.get(i) instanceof Dict ? (Dict) pl.get(i) : null;
                if ("FlateDecode".equals(n) || "Fl".equals(n)) {
                    cur = inflate(cur);
                    if (parms != null) cur = predictor(cur, parms);
                } else if ("ASCIIHexDecode".equals(n) || "AHx".equals(n)) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    int hi = -1;
                    for (byte b : cur) {
                        if (b == '>') break;
                        int h = Character.digit(b & 255, 16);
                        if (h < 0) continue;
                        if (hi < 0) hi = h; else { bo.write(hi * 16 + h); hi = -1; }
                    }
                    if (hi >= 0) bo.write(hi * 16);
                    cur = bo.toByteArray();
                } else if ("ASCII85Decode".equals(n) || "A85".equals(n)) {
                    cur = ascii85(cur);
                } else if ("DCTDecode".equals(n) || "DCT".equals(n) || "JPXDecode".equals(n)
                        || "CCITTFaxDecode".equals(n) || "JBIG2Decode".equals(n)) {
                    res.data = cur; res.stop = n; return res;
                } else return null; // LZW, RunLength... non pris en charge
            }
            res.data = cur;
            return res;
        }

        static byte[] inflate(byte[] in) {
            Inflater inf = new Inflater();
            inf.setInput(in);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            try {
                while (!inf.finished()) {
                    int n = inf.inflate(buf);
                    if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                    bo.write(buf, 0, n);
                }
            } catch (DataFormatException e) { /* flux tronque : on garde ce qu'on a */ }
            inf.end();
            return bo.toByteArray();
        }

        byte[] predictor(byte[] d, Dict parms) {
            int pred = (int) num(parms.get("Predictor"), 1);
            if (pred < 10) return d;
            int colors = (int) num(parms.get("Colors"), 1), bpc = (int) num(parms.get("BitsPerComponent"), 8),
                cols = (int) num(parms.get("Columns"), 1);
            int bpp = Math.max(1, (colors * bpc + 7) / 8), row = (cols * colors * bpc + 7) / 8;
            int rows = d.length / (row + 1);
            byte[] out = new byte[rows * row];
            byte[] prev = new byte[row], cur = new byte[row];
            for (int y = 0; y < rows; y++) {
                int ft = d[y * (row + 1)] & 255;
                System.arraycopy(d, y * (row + 1) + 1, cur, 0, row);
                for (int i = 0; i < row; i++) {
                    int a = i >= bpp ? cur[i - bpp] & 255 : 0, b = prev[i] & 255, c = i >= bpp ? prev[i - bpp] & 255 : 0;
                    int x = cur[i] & 255, v;
                    switch (ft) {
                        case 1: v = x + a; break;
                        case 2: v = x + b; break;
                        case 3: v = x + ((a + b) >> 1); break;
                        case 4: {
                            int p = a + b - c, pa = Math.abs(p - a), pb = Math.abs(p - b), pc = Math.abs(p - c);
                            v = x + (pa <= pb && pa <= pc ? a : pb <= pc ? b : c);
                            break;
                        }
                        default: v = x;
                    }
                    cur[i] = (byte) v;
                }
                System.arraycopy(cur, 0, out, y * row, row);
                byte[] t = prev; prev = cur; cur = t;
            }
            return out;
        }

        static byte[] ascii85(byte[] in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            long[] t = new long[5];
            int n = 0;
            for (int i = 0; i < in.length; i++) {
                int c = in[i] & 255;
                if (c == '~') break;
                if (Lexer.ws(c)) continue;
                if (c == 'z' && n == 0) { bo.write(0); bo.write(0); bo.write(0); bo.write(0); continue; }
                if (c < '!' || c > 'u') continue;
                t[n++] = c - '!';
                if (n == 5) {
                    long v = 0;
                    for (int k = 0; k < 5; k++) v = v * 85 + t[k];
                    for (int k = 3; k >= 0; k--) bo.write((int) (v >> (k * 8)) & 255);
                    n = 0;
                }
            }
            if (n > 1) {
                for (int k = n; k < 5; k++) t[k] = 84;
                long v = 0;
                for (int k = 0; k < 5; k++) v = v * 85 + t[k];
                for (int k = 3; k > 4 - n; k--) bo.write((int) (v >> (k * 8)) & 255);
            }
            return bo.toByteArray();
        }
    }

    // =====================================================================
    //  Polices PDF
    // =====================================================================
    static final Map<String, String> GLYPHS = new HashMap<>();
    static {
        String[][] g = {
            {"space", " "}, {"period", "."}, {"comma", ","}, {"hyphen", "-"}, {"minus", "\u2212"}, {"endash", "\u2013"},
            {"emdash", "\u2014"}, {"quoteright", "\u2019"}, {"quoteleft", "\u2018"}, {"quotedblleft", "\u201C"},
            {"quotedblright", "\u201D"}, {"quotesingle", "'"}, {"quotedbl", "\""}, {"colon", ":"}, {"semicolon", ";"},
            {"exclam", "!"}, {"question", "?"}, {"slash", "/"}, {"backslash", "\\"}, {"parenleft", "("},
            {"parenright", ")"}, {"bracketleft", "["}, {"bracketright", "]"}, {"braceleft", "{"}, {"braceright", "}"},
            {"ampersand", "&"}, {"percent", "%"}, {"dollar", "$"}, {"numbersign", "#"}, {"at", "@"}, {"asterisk", "*"},
            {"plus", "+"}, {"equal", "="}, {"less", "<"}, {"greater", ">"}, {"underscore", "_"}, {"bullet", "\u2022"},
            {"ellipsis", "\u2026"}, {"fi", "fi"}, {"fl", "fl"}, {"ff", "ff"}, {"ffi", "ffi"}, {"ffl", "ffl"},
            {"zero", "0"}, {"one", "1"}, {"two", "2"}, {"three", "3"}, {"four", "4"}, {"five", "5"}, {"six", "6"},
            {"seven", "7"}, {"eight", "8"}, {"nine", "9"}, {"eacute", "\u00E9"}, {"egrave", "\u00E8"},
            {"agrave", "\u00E0"}, {"ecircumflex", "\u00EA"}, {"ccedilla", "\u00E7"}, {"ugrave", "\u00F9"},
            {"euro", "\u20AC"}, {"degree", "\u00B0"}, {"copyright", "\u00A9"}, {"registered", "\u00AE"},
            {"guillemotleft", "\u00AB"}, {"guillemotright", "\u00BB"}, {"nbspace", " "}, {"tilde", "~"}, {"asciitilde", "~"},
            {"asciicircum", "^"}, {"grave", "`"}, {"bar", "|"}
        };
        for (String[] x : g) GLYPHS.put(x[0], x[1]);
    }

    static final class Font {
        String base = "Unknown";
        boolean cid;
        final Map<Integer, String> uni = new HashMap<>();
        final Map<Integer, Double> widths = new HashMap<>();
        double dw = 1000, missing = 500;
        final String[] diff = new String[256];
        boolean mono;

        int[] codes(byte[] s) {
            if (cid) {
                int[] c = new int[s.length / 2];
                for (int i = 0; i < c.length; i++) c[i] = ((s[2 * i] & 255) << 8) | (s[2 * i + 1] & 255);
                return c;
            }
            int[] c = new int[s.length];
            for (int i = 0; i < c.length; i++) c[i] = s[i] & 255;
            return c;
        }
        String text(int code) {
            String u = uni.get(code);
            if (u != null) return u;
            if (cid) return code > 0 ? String.valueOf((char) code) : "";
            if (code < 256 && diff[code] != null) {
                String g = diff[code];
                String t = GLYPHS.get(g);
                if (t != null) return t;
                if (g.length() == 1) return g;
                if (g.matches("uni[0-9A-Fa-f]{4}")) return String.valueOf((char) Integer.parseInt(g.substring(3), 16));
            }
            if (code == 0) return "";
            try { return new String(new byte[]{(byte) code}, "windows-1252"); } catch (Exception e) { return "?"; }
        }
        java.awt.Font awt;
        final Map<Integer, Double> est = new HashMap<>();
        double width(int code) {
            Double w = widths.get(code);
            if (w != null) return w;
            if (cid) return dw;
            if (!widths.isEmpty()) return missing;
            // police standard sans /Widths : on mesure avec les polices du systeme (JDK)
            Double e = est.get(code);
            if (e == null) { e = awtWidth(code); est.put(code, e); }
            return e;
        }
        double awtWidth(int code) {
            try {
                if (awt == null) {
                    String b = base.toLowerCase();
                    String[] chain = mono ? new String[]{"Courier New", "Liberation Mono", "Monospaced"}
                            : (b.contains("times") || (b.contains("serif") && !b.contains("sans")))
                                ? new String[]{"Times New Roman", "Liberation Serif", "Serif"}
                                : new String[]{"Arial", "Liberation Sans", "SansSerif"};
                    int st = (b.contains("bold") ? 1 : 0) | (b.contains("italic") || b.contains("oblique") ? 2 : 0);
                    for (String fam : chain) {
                        java.awt.Font cand = new java.awt.Font(fam, st, 1000);
                        if (cand.getFamily().equalsIgnoreCase(fam) || fam.equals(chain[chain.length - 1])) { awt = cand; break; }
                    }
                }
                String t = text(code);
                if (t.isEmpty()) return missing;
                return awt.getStringBounds(t, new java.awt.font.FontRenderContext(null, true, true)).getWidth();
            } catch (Throwable ex) { return mono ? 600 : (code == 32 ? 278 : missing); }
        }
    }

    static String hex16(String h) {
        if (h.length() % 2 == 1) h += "0";
        byte[] b = new byte[h.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        return b.length == 1 ? String.valueOf((char) (b[0] & 255)) : new String(b, StandardCharsets.UTF_16BE);
    }
    static void parseCMap(byte[] b, Map<Integer, String> m) {
        String s = new String(b, StandardCharsets.ISO_8859_1);
        Matcher bc = Pattern.compile("beginbfchar(.*?)endbfchar", Pattern.DOTALL).matcher(s);
        while (bc.find()) {
            Matcher h = Pattern.compile("<([0-9A-Fa-f]+)>\\s*<([0-9A-Fa-f]*)>").matcher(bc.group(1));
            while (h.find()) m.put(Integer.parseInt(h.group(1), 16), hex16(h.group(2)));
        }
        Matcher br = Pattern.compile("beginbfrange(.*?)endbfrange", Pattern.DOTALL).matcher(s);
        while (br.find()) {
            Matcher h = Pattern.compile("<([0-9A-Fa-f]+)>\\s*<([0-9A-Fa-f]+)>\\s*(<[0-9A-Fa-f]*>|\\[[^\\]]*\\])").matcher(br.group(1));
            while (h.find()) {
                int lo = Integer.parseInt(h.group(1), 16), hi = Integer.parseInt(h.group(2), 16);
                if (hi - lo > 65535) continue;
                String g3 = h.group(3);
                if (g3.startsWith("<")) {
                    String base = hex16(g3.substring(1, g3.length() - 1));
                    for (int c = lo; c <= hi && !base.isEmpty(); c++) {
                        int last = base.codePointBefore(base.length()) + (c - lo);
                        m.put(c, base.substring(0, base.length() - Character.charCount(base.codePointBefore(base.length())))
                                + new String(Character.toChars(last)));
                    }
                } else {
                    Matcher e = Pattern.compile("<([0-9A-Fa-f]*)>").matcher(g3);
                    int c = lo;
                    while (e.find() && c <= hi) m.put(c++, hex16(e.group(1)));
                }
            }
        }
    }

    // =====================================================================
    //  Sortie
    // =====================================================================
    static final class Run { double x0, x1, y, size; String fam, sty, color, text; }
    static final class Seg {
        final List<Run> runs = new ArrayList<>();
        double x0, x1, y, size;
        String text() {
            StringBuilder sb = new StringBuilder();
            for (Run r : runs) sb.append(r.text);
            return sb.toString();
        }
    }
    static final class Block { final List<Seg> lines = new ArrayList<>(); double x0, x1; }
    static final class Span { String text, fam, sty, color; double size; }
    static final class PageOut {
        double w, h;
        final List<String> shapes = new ArrayList<>();
        final List<String> frames = new ArrayList<>();
        final List<Run> runs = new ArrayList<>();
        String spreadId, pageId;
    }

    static final class Converter {
        final Pdf pdf;
        final boolean exact;
        final Path out;
        final Path linksDir;
        final Properties fontMap = new Properties();
        int uid = 1, imgCount = 0, nShapes = 0, nFrames = 0, nImages = 0, nRotated = 0, nNoUni = 0;
        final Map<String, String> colors = new LinkedHashMap<>();
        final Map<String, String> stories = new LinkedHashMap<>(); // id -> xml
        final Set<String> warnings = new LinkedHashSet<>();
        final Map<Dict, Font> fontCache = new IdentityHashMap<>();
        final Map<Object, Path> imageCache = new IdentityHashMap<>();
        final Set<String> usedFonts = new TreeSet<>();

        Converter(Pdf pdf, boolean exact, Path out) {
            this.pdf = pdf; this.exact = exact; this.out = out;
            String n = out.getFileName().toString().replaceAll("(?i)\\.idml$", "");
            this.linksDir = (out.getParent() == null ? Paths.get(".") : out.getParent()).resolve(n + "_Links");
            Path fm = Paths.get("fontmap.properties");
            if (Files.exists(fm)) {
                try (InputStream is = Files.newInputStream(fm)) { fontMap.load(new InputStreamReader(is, StandardCharsets.UTF_8)); }
                catch (IOException e) { warnings.add("fontmap.properties illisible"); }
            }
        }
        String id() { return "u" + Integer.toHexString(uid++); }

        // ---------- couleurs ----------
        String rgb(double r, double g, double b) {
            int R = clamp(r), G = clamp(g), B = clamp(b);
            if (R == 0 && G == 0 && B == 0) return "Color/Black";
            String self = String.format("Color/RGB_%02x%02x%02x", R, G, B);
            colors.putIfAbsent(self, "<Color Self=\"" + self + "\" Model=\"Process\" Space=\"RGB\" ColorValue=\"" + R + " " + G + " " + B
                    + "\" Name=\"R=" + R + " G=" + G + " B=" + B + "\" ColorEditable=\"true\" ColorRemovable=\"true\" Visible=\"true\"/>");
            return self;
        }
        String cmyk(double c, double m, double y, double k) {
            int C = pct(c), M = pct(m), Y = pct(y), K = pct(k);
            if (C == 0 && M == 0 && Y == 0 && K == 100) return "Color/Black";
            String self = "Color/CMYK_" + C + "_" + M + "_" + Y + "_" + K;
            colors.putIfAbsent(self, "<Color Self=\"" + self + "\" Model=\"Process\" Space=\"CMYK\" ColorValue=\"" + C + " " + M + " " + Y + " " + K
                    + "\" Name=\"C=" + C + " M=" + M + " Y=" + Y + " K=" + K + "\" ColorEditable=\"true\" ColorRemovable=\"true\" Visible=\"true\"/>");
            return self;
        }
        static int clamp(double v) { return (int) Math.round(Math.max(0, Math.min(1, v)) * 255); }
        static int pct(double v) { return (int) Math.round(Math.max(0, Math.min(1, v)) * 100); }

        // ---------- polices ----------
        Font font(Dict fd) {
            if (fd == null) return new Font();
            Font f = fontCache.get(fd);
            if (f != null) return f;
            f = new Font();
            fontCache.put(fd, f);
            try {
                String st = Pdf.nm(fd.get("Subtype"));
                f.base = Optional.ofNullable(Pdf.nm(pdf.r(fd.get("BaseFont")))).orElse("Unknown");
                Object tu = pdf.r(fd.get("ToUnicode"));
                if (tu instanceof PStream) {
                    Decoded dc = pdf.decode((PStream) tu);
                    if (dc != null) parseCMap(dc.data, f.uni);
                }
                if ("Type0".equals(st)) {
                    f.cid = true;
                    List<Object> df = pdf.arr(fd.get("DescendantFonts"));
                    Dict c = df != null && !df.isEmpty() ? pdf.d(df.get(0)) : null;
                    if (c != null) {
                        f.dw = pdf.num(c.get("DW"), 1000);
                        List<Object> w = pdf.arr(c.get("W"));
                        if (w != null) {
                            for (int i = 0; i < w.size(); ) {
                                int c0 = (int) pdf.num(w.get(i), 0);
                                Object nx = i + 1 < w.size() ? pdf.r(w.get(i + 1)) : null;
                                if (nx instanceof List) {
                                    List<Object> l = pdf.arr(nx);
                                    for (int k = 0; k < l.size(); k++) f.widths.put(c0 + k, pdf.num(l.get(k), f.dw));
                                    i += 2;
                                } else if (i + 2 < w.size()) {
                                    int c1 = (int) pdf.num(nx, 0);
                                    double ww = pdf.num(w.get(i + 2), f.dw);
                                    for (int k = c0; k <= c1 && k - c0 < 70000; k++) f.widths.put(k, ww);
                                    i += 3;
                                } else break;
                            }
                        }
                    }
                } else {
                    int first = (int) pdf.num(fd.get("FirstChar"), 0);
                    List<Object> w = pdf.arr(fd.get("Widths"));
                    if (w != null) for (int i = 0; i < w.size(); i++) f.widths.put(first + i, pdf.num(w.get(i), 0));
                    Dict desc = pdf.d(fd.get("FontDescriptor"));
                    if (desc != null) f.missing = pdf.num(desc.get("MissingWidth"), 500);
                    Object enc = pdf.r(fd.get("Encoding"));
                    Dict ed = enc instanceof Dict ? (Dict) enc : null;
                    if (ed != null) {
                        List<Object> dif = pdf.arr(ed.get("Differences"));
                        if (dif != null) {
                            int code = 0;
                            for (Object o : dif) {
                                o = pdf.r(o);
                                if (o instanceof Double) code = ((Double) o).intValue();
                                else if (o instanceof Name && code < 256) f.diff[code++] = ((Name) o).v;
                            }
                        }
                    }
                }
                f.mono = f.base.toLowerCase().contains("courier") || f.base.toLowerCase().contains("mono");
            } catch (RuntimeException e) { warnings.add("police partiellement lue : " + f.base); }
            return f;
        }

        String[] fontNames(String base) {
            String n = base.replaceFirst("^[A-Z]{6}\\+", "");
            String mapped = fontMap.getProperty(n);
            if (mapped != null && mapped.contains("|")) return mapped.split("\\|", 2);
            int i = n.indexOf('-');
            if (i < 0) i = n.indexOf(',');
            String fam = i > 0 ? n.substring(0, i) : n, sty = i > 0 ? n.substring(i + 1) : "";
            Matcher m = Pattern.compile("(Bold|Italic|Oblique|Regular|Light|Medium|Semibold|Black)+$").matcher(fam);
            if (i < 0 && m.find() && m.start() > 2) { sty = fam.substring(m.start()); fam = fam.substring(0, m.start()); }
            fam = fam.replaceAll("(PSMT|MT|PS)$", "").replaceAll("(?<=[a-z])(?=[A-Z])", " ").trim();
            sty = sty.replaceAll("(PSMT|MT|PS)$", "").replaceAll("(?<=[a-z])(?=[A-Z])", " ").trim();
            if (sty.isEmpty() || sty.equalsIgnoreCase("Roman") || sty.equalsIgnoreCase("Book") || sty.equalsIgnoreCase("Normal")) sty = "Regular";
            if (sty.equalsIgnoreCase("Oblique")) sty = "Italic";
            return new String[]{fam, sty};
        }

        // ---------- conversion ----------
        void run() throws IOException {
            List<Dict> pages = pdf.pages();
            if (pages.isEmpty()) throw new IOException("Aucune page trouvee dans ce PDF.");
            List<PageOut> outs = new ArrayList<>();
            int pn = 0;
            for (Dict pg : pages) {
                pn++;
                try { outs.add(convertPage(pg)); }
                catch (RuntimeException e) { warnings.add("page " + pn + " : " + e); }
            }
            writeIdml(outs);
            System.out.println("OK  -> " + out.toAbsolutePath());
            System.out.println("Pages : " + outs.size() + " | blocs de texte : " + nFrames + " | formes : " + nShapes + " | images : " + nImages);
            System.out.println("Polices utilisees (a verifier dans InDesign > Texte > Rechercher une police) :");
            for (String f : usedFonts) System.out.println("   " + f);
            if (nRotated > 0) warnings.add(nRotated + " bloc(s) de texte pivote(s) : place(s) sans rotation");
            if (nNoUni > 0) warnings.add(nNoUni + " caractere(s) sans correspondance Unicode (police sans ToUnicode)");
            for (String w : warnings) System.out.println("Attention : " + w);
        }

        PageOut convertPage(Dict pg) {
            List<Object> bx = pdf.arr(pg.containsKey("CropBox") ? pg.get("CropBox") : pg.get("MediaBox"));
            double llx = 0, lly = 0, urx = 595.28, ury = 841.89;
            if (bx != null && bx.size() >= 4) {
                double a = pdf.num(bx.get(0), 0), b = pdf.num(bx.get(1), 0), c = pdf.num(bx.get(2), 595), d = pdf.num(bx.get(3), 842);
                llx = Math.min(a, c); lly = Math.min(b, d); urx = Math.max(a, c); ury = Math.max(b, d);
            }
            if (pdf.num(pg.get("Rotate"), 0) % 360 != 0) warnings.add("page avec /Rotate : rotation ignoree");
            PageOut po = new PageOut();
            po.w = urx - llx; po.h = ury - lly;
            po.spreadId = id(); po.pageId = id();
            Interp ip = new Interp(po, llx, lly);
            Dict res = pdf.d(pg.get("Resources"));
            Object c = pdf.r(pg.get("Contents"));
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            List<Object> parts = c instanceof List ? pdf.arr(c) : Collections.singletonList(c);
            for (Object o : parts) {
                o = pdf.r(o);
                if (o instanceof PStream) {
                    Decoded dc = pdf.decode((PStream) o);
                    if (dc != null && dc.stop == null) { bo.write(dc.data, 0, dc.data.length); bo.write(10); }
                }
            }
            ip.exec(bo.toByteArray(), res == null ? new Dict() : res, 0);
            layout(po);
            return po;
        }

        // ---------- interpreteur de flux de contenu ----------
        final class GState implements Cloneable {
            double[] ctm = {1, 0, 0, 1, 0, 0};
            Font font; double fs = 1, tc, tw, tz = 1, tl, ts; int tr = 0;
            String fill = "Color/Black", stroke = "Color/Black"; double lw = 1;
            boolean fillSep, strokeSep;
            GState copy() {
                try { GState g = (GState) clone(); g.ctm = ctm.clone(); return g; } catch (CloneNotSupportedException e) { throw new RuntimeException(e); }
            }
        }

        final class Interp {
            final PageOut po; final double llx, lly;
            GState gs = new GState();
            final Deque<GState> stack = new ArrayDeque<>();
            double[] tm = {1, 0, 0, 1, 0, 0}, tlm = {1, 0, 0, 1, 0, 0};
            List<List<double[]>> path = new ArrayList<>();
            List<Boolean> closed = new ArrayList<>();
            double cx, cy;
            // run en cours
            StringBuilder sb; double rx0, ry0, rsize; Font rfont;

            Interp(PageOut po, double llx, double lly) { this.po = po; this.llx = llx; this.lly = lly; }

            double[] tf(double x, double y, double[] m) { return new double[]{x * m[0] + y * m[2] + m[4], x * m[1] + y * m[3] + m[5]}; }
            double[] pagePt(double x, double y) {
                double[] p = tf(x, y, gs.ctm);
                return new double[]{p[0] - llx, po.h - (p[1] - lly)};
            }
            double n(List<Object> st, int i) { return i >= 0 && i < st.size() && st.get(i) instanceof Double ? (Double) st.get(i) : 0; }

            void exec(byte[] content, Dict res, int depth) {
                Lexer lx = new Lexer(content, 0);
                List<Object> st = new ArrayList<>();
                while (true) {
                    Object o = lx.next(false);
                    if (o == EOF) break;
                    if (!(o instanceof Op)) { st.add(o); if (st.size() > 300) st.remove(0); continue; }
                    try { handle(((Op) o).s, st, lx, content, res, depth); }
                    catch (RuntimeException e) { warnings.add("operateur " + ((Op) o).s + " : " + e); }
                    st.clear();
                }
            }

            void handle(String op, List<Object> st, Lexer lx, byte[] content, Dict res, int depth) {
                switch (op) {
                    case "q": stack.push(gs.copy()); break;
                    case "Q": if (!stack.isEmpty()) gs = stack.pop(); break;
                    case "cm": gs.ctm = mul(new double[]{n(st, 0), n(st, 1), n(st, 2), n(st, 3), n(st, 4), n(st, 5)}, gs.ctm); break;
                    case "w": gs.lw = n(st, 0); break;
                    case "g": gs.fill = rgbOf(n(st, 0), n(st, 0), n(st, 0)); gs.fillSep = false; break;
                    case "G": gs.stroke = rgbOf(n(st, 0), n(st, 0), n(st, 0)); gs.strokeSep = false; break;
                    case "rg": gs.fill = rgbOf(n(st, 0), n(st, 1), n(st, 2)); gs.fillSep = false; break;
                    case "RG": gs.stroke = rgbOf(n(st, 0), n(st, 1), n(st, 2)); gs.strokeSep = false; break;
                    case "k": gs.fill = cmyk(n(st, 0), n(st, 1), n(st, 2), n(st, 3)); gs.fillSep = false; break;
                    case "K": gs.stroke = cmyk(n(st, 0), n(st, 1), n(st, 2), n(st, 3)); gs.strokeSep = false; break;
                    case "cs": case "CS": {
                        Object nmv = st.isEmpty() ? null : st.get(0);
                        boolean sep = false;
                        if (nmv instanceof Name) {
                            Dict csd = pdf.d(res.get("ColorSpace"));
                            Object def = csd == null ? null : pdf.r(csd.get(((Name) nmv).v));
                            if (def instanceof List) {
                                String t = Pdf.nm(pdf.r(((List<?>) def).get(0)));
                                sep = "Separation".equals(t);
                            }
                        }
                        if (op.equals("cs")) gs.fillSep = sep; else gs.strokeSep = sep;
                        break;
                    }
                    case "sc": case "scn": case "SC": case "SCN": {
                        List<Double> v = new ArrayList<>();
                        for (Object o : st) if (o instanceof Double) v.add((Double) o);
                        boolean fillOp = op.equals("sc") || op.equals("scn");
                        String col = null;
                        boolean sep = fillOp ? gs.fillSep : gs.strokeSep;
                        if (v.size() == 1) { double t = sep ? 1 - v.get(0) : v.get(0); col = rgbOf(t, t, t); }
                        else if (v.size() == 3) col = rgbOf(v.get(0), v.get(1), v.get(2));
                        else if (v.size() == 4) col = cmyk(v.get(0), v.get(1), v.get(2), v.get(3));
                        if (col != null) { if (fillOp) gs.fill = col; else gs.stroke = col; }
                        break;
                    }
                    // ---- chemins ----
                    case "m": { cx = n(st, 0); cy = n(st, 1); startSub(cx, cy); break; }
                    case "l": { if (path.isEmpty()) startSub(cx, cy); lineTo(n(st, 0), n(st, 1)); break; }
                    case "c": { if (path.isEmpty()) startSub(cx, cy); curveTo(n(st, 0), n(st, 1), n(st, 2), n(st, 3), n(st, 4), n(st, 5)); break; }
                    case "v": { if (path.isEmpty()) startSub(cx, cy); curveTo(cx, cy, n(st, 0), n(st, 1), n(st, 2), n(st, 3)); break; }
                    case "y": { if (path.isEmpty()) startSub(cx, cy); curveTo(n(st, 0), n(st, 1), n(st, 2), n(st, 3), n(st, 2), n(st, 3)); break; }
                    case "h": if (!closed.isEmpty()) closed.set(closed.size() - 1, true); break;
                    case "re": {
                        double x = n(st, 0), y = n(st, 1), w = n(st, 2), h = n(st, 3);
                        startSub(x, y); lineTo(x + w, y); lineTo(x + w, y + h); lineTo(x, y + h);
                        closed.set(closed.size() - 1, true);
                        cx = x; cy = y;
                        break;
                    }
                    case "f": case "F": case "f*": paint(true, false); break;
                    case "S": paint(false, true); break;
                    case "s": if (!closed.isEmpty()) closed.set(closed.size() - 1, true); paint(false, true); break;
                    case "B": case "B*": paint(true, true); break;
                    case "b": case "b*": if (!closed.isEmpty()) closed.set(closed.size() - 1, true); paint(true, true); break;
                    case "n": clearPath(); break;
                    // ---- texte ----
                    case "BT": tm = new double[]{1, 0, 0, 1, 0, 0}; tlm = tm.clone(); break;
                    case "ET": break;
                    case "Tc": gs.tc = n(st, 0); break;
                    case "Tw": gs.tw = n(st, 0); break;
                    case "Tz": gs.tz = n(st, 0) / 100.0; break;
                    case "TL": gs.tl = n(st, 0); break;
                    case "Tr": gs.tr = (int) n(st, 0); break;
                    case "Ts": gs.ts = n(st, 0); break;
                    case "Tf": {
                        gs.fs = n(st, 1);
                        if (!st.isEmpty() && st.get(0) instanceof Name) {
                            Dict fonts = pdf.d(res.get("Font"));
                            gs.font = font(fonts == null ? null : pdf.d(fonts.get(((Name) st.get(0)).v)));
                        }
                        break;
                    }
                    case "Td": tlm = mul(new double[]{1, 0, 0, 1, n(st, 0), n(st, 1)}, tlm); tm = tlm.clone(); break;
                    case "TD": gs.tl = -n(st, 1); tlm = mul(new double[]{1, 0, 0, 1, n(st, 0), n(st, 1)}, tlm); tm = tlm.clone(); break;
                    case "Tm": tm = new double[]{n(st, 0), n(st, 1), n(st, 2), n(st, 3), n(st, 4), n(st, 5)}; tlm = tm.clone(); break;
                    case "T*": nextLine(); break;
                    case "Tj": beginRun(); showString(st.isEmpty() ? null : st.get(0)); endRun(); break;
                    case "'": nextLine(); beginRun(); showString(st.isEmpty() ? null : st.get(0)); endRun(); break;
                    case "\"": gs.tw = n(st, 0); gs.tc = n(st, 1); nextLine(); beginRun(); showString(st.size() > 2 ? st.get(2) : null); endRun(); break;
                    case "TJ": {
                        beginRun();
                        if (!st.isEmpty() && st.get(0) instanceof List) {
                            for (Object e : (List<?>) st.get(0)) {
                                if (e instanceof Double) {
                                    double adj = (Double) e;
                                    tm = mul(new double[]{1, 0, 0, 1, -adj / 1000.0 * gs.fs * gs.tz, 0}, tm);
                                    if (-adj > 180 && sb != null && sb.length() > 0 && sb.charAt(sb.length() - 1) != ' ') sb.append(' ');
                                } else showString(e);
                            }
                        }
                        endRun();
                        break;
                    }
                    case "Do": {
                        if (st.isEmpty() || !(st.get(0) instanceof Name)) break;
                        Dict xo = pdf.d(res.get("XObject"));
                        Object x = xo == null ? null : pdf.r(xo.get(((Name) st.get(0)).v));
                        if (!(x instanceof PStream)) break;
                        PStream xs = (PStream) x;
                        String sub = Pdf.nm(xs.d.get("Subtype"));
                        if ("Image".equals(sub)) emitImage(xs);
                        else if ("Form".equals(sub) && depth < 8) {
                            Decoded dc = pdf.decode(xs);
                            if (dc == null || dc.stop != null) break;
                            GState saved = gs.copy();
                            double[] savedTm = tm.clone(), savedTlm = tlm.clone();
                            List<Object> mx = pdf.arr(xs.d.get("Matrix"));
                            if (mx != null && mx.size() >= 6)
                                gs.ctm = mul(new double[]{pdf.num(mx.get(0), 1), pdf.num(mx.get(1), 0), pdf.num(mx.get(2), 0),
                                        pdf.num(mx.get(3), 1), pdf.num(mx.get(4), 0), pdf.num(mx.get(5), 0)}, gs.ctm);
                            Dict fr = pdf.d(xs.d.get("Resources"));
                            Deque<GState> savedStack = new ArrayDeque<>(stack);
                            exec(dc.data, fr == null ? res : fr, depth + 1);
                            stack.clear(); stack.addAll(savedStack);
                            gs = saved; tm = savedTm; tlm = savedTlm;
                        }
                        break;
                    }
                    case "BI": {
                        // image en ligne : on saute jusqu'a EI
                        int p = lx.p;
                        byte[] a = content;
                        while (p < a.length) {
                            if (a[p] == 'E' && p + 1 < a.length && a[p + 1] == 'I' && p > 0 && Lexer.ws(a[p - 1] & 255)
                                    && (p + 2 >= a.length || Lexer.ws(a[p + 2] & 255))) { p += 2; break; }
                            p++;
                        }
                        lx.p = p;
                        warnings.add("image en ligne ignoree");
                        break;
                    }
                    default: break;
                }
            }

            String rgbOf(double r, double g, double b) { return rgb(r, g, b); }

            void startSub(double x, double y) {
                path.add(new ArrayList<>());
                closed.add(false);
                addPt(x, y, x, y, x, y);
                cx = x; cy = y;
            }
            void addPt(double ax, double ay, double lx, double ly, double rx, double ry) {
                double[] a = pagePt(ax, ay), l = pagePt(lx, ly), r = pagePt(rx, ry);
                path.get(path.size() - 1).add(new double[]{a[0], a[1], l[0], l[1], r[0], r[1]});
            }
            void lineTo(double x, double y) { addPt(x, y, x, y, x, y); cx = x; cy = y; }
            void curveTo(double x1, double y1, double x2, double y2, double x3, double y3) {
                List<double[]> sp = path.get(path.size() - 1);
                double[] c1 = pagePt(x1, y1);
                double[] last = sp.get(sp.size() - 1);
                last[4] = c1[0]; last[5] = c1[1];
                addPt(x3, y3, x2, y2, x3, y3);
                cx = x3; cy = y3;
            }
            void clearPath() { path = new ArrayList<>(); closed = new ArrayList<>(); }

            void paint(boolean fill, boolean stroke) {
                if (path.isEmpty()) return;
                String fc = fill ? gs.fill : "Swatch/None", sc = stroke ? gs.stroke : "Swatch/None";
                double sw = stroke ? gs.lw * Math.sqrt(Math.abs(gs.ctm[0] * gs.ctm[3] - gs.ctm[1] * gs.ctm[2])) : 0;
                boolean allOpen = true;
                for (Boolean b : closed) if (b) allOpen = false;
                if (!fill && !stroke) { clearPath(); return; }
                StringBuilder x = new StringBuilder();
                x.append("<Polygon Self=\"").append(id()).append("\" ContentType=\"Unassigned\" ItemTransform=\"1 0 0 1 0 0\" ItemLayer=\"u_layer\" FillColor=\"")
                        .append(fc).append("\" StrokeColor=\"").append(sc).append("\" StrokeWeight=\"").append(f(sw)).append("\">");
                x.append("<Properties><PathGeometry>");
                for (int i = 0; i < path.size(); i++) {
                    x.append("<GeometryPathType PathOpen=\"").append(closed.get(i) ? "false" : "true").append("\"><PathPointArray>");
                    for (double[] p : path.get(i)) {
                        x.append("<PathPointType Anchor=\"").append(sp(p[0], p[1])).append("\" LeftDirection=\"").append(sp(p[2], p[3]))
                                .append("\" RightDirection=\"").append(sp(p[4], p[5])).append("\"/>");
                    }
                    x.append("</PathPointArray></GeometryPathType>");
                }
                x.append("</PathGeometry></Properties></Polygon>");
                po.shapes.add(x.toString());
                nShapes++;
                clearPath();
            }
            String sp(double px, double py) { return f(px - po.w / 2) + " " + f(py - po.h / 2); }

            // ---- texte ----
            void nextLine() { tlm = mul(new double[]{1, 0, 0, 1, 0, -gs.tl}, tlm); tm = tlm.clone(); }
            double[] trm() { return mul(mul(new double[]{gs.fs * gs.tz, 0, 0, gs.fs, 0, gs.ts}, tm), gs.ctm); }
            void beginRun() { sb = null; }
            void showString(Object o) {
                if (!(o instanceof Str) || gs.font == null) return;
                Font fnt = gs.font;
                byte[] s = ((Str) o).b;
                for (int code : fnt.codes(s)) {
                    if (sb == null) {
                        sb = new StringBuilder();
                        double[] t = trm();
                        rx0 = t[4] - llx; ry0 = po.h - (t[5] - lly);
                        double[] mm = mul(tm, gs.ctm);
                        rsize = gs.fs * Math.hypot(mm[2], mm[3]);
                        if (Math.abs(mm[1]) > 0.2 * Math.abs(mm[0]) && Math.abs(mm[1]) > 0.01) nRotated++;
                        rfont = fnt;
                    }
                    String u = fnt.text(code);
                    if (u.isEmpty() && fnt.uni.isEmpty() && fnt.cid) nNoUni++;
                    sb.append(u);
                    double adv = (fnt.width(code) / 1000.0 * gs.fs + gs.tc + (!fnt.cid && code == 32 ? gs.tw : 0)) * gs.tz;
                    tm = mul(new double[]{1, 0, 0, 1, adv, 0}, tm);
                }
            }
            void endRun() {
                if (sb == null || sb.toString().trim().isEmpty() || gs.tr == 3) { sb = null; return; }
                double[] t = trm();
                Run r = new Run();
                r.x0 = rx0; r.y = ry0; r.size = rsize; r.x1 = t[4] - llx;
                String[] fn = fontNames(rfont.base);
                r.fam = fn[0]; r.sty = fn[1];
                usedFonts.add(fn[0] + " / " + fn[1]);
                r.color = gs.fill;
                r.text = sb.toString().replace('\u00A0', ' ');
                if (r.x1 < r.x0) r.x1 = r.x0 + r.text.length() * r.size * 0.5;
                po.runs.add(r);
                sb = null;
            }

            // ---- images ----
            void emitImage(PStream im) {
                try {
                    double[][] c = {pagePt(0, 0), pagePt(1, 0), pagePt(0, 1), pagePt(1, 1)};
                    double x0 = 1e18, y0 = 1e18, x1 = -1e18, y1 = -1e18;
                    for (double[] p : c) { x0 = Math.min(x0, p[0]); y0 = Math.min(y0, p[1]); x1 = Math.max(x1, p[0]); y1 = Math.max(y1, p[1]); }
                    double[] hw = new double[2];
                    Path file = saveImage(im, hw);
                    if (file == null || hw[0] <= 0) return;
                    double w = x1 - x0, h = y1 - y0;
                    double sx = w / hw[0], sy = h / hw[1];
                    String path0 = "<PathGeometry><GeometryPathType PathOpen=\"false\"><PathPointArray>"
                            + pt(x0, y0) + pt(x0, y1) + pt(x1, y1) + pt(x1, y0) + "</PathPointArray></GeometryPathType></PathGeometry>";
                    String x = "<Rectangle Self=\"" + id() + "\" ContentType=\"GraphicType\" ItemTransform=\"1 0 0 1 0 0\" ItemLayer=\"u_layer\" "
                            + "FillColor=\"Swatch/None\" StrokeColor=\"Swatch/None\" StrokeWeight=\"0\"><Properties>" + path0 + "</Properties>"
                            + "<Image Self=\"" + id() + "\" ItemTransform=\"" + f(sx) + " 0 0 " + f(sy) + " " + f(x0 - po.w / 2) + " " + f(y0 - po.h / 2) + "\">"
                            + "<Properties><GraphicBounds Left=\"0\" Top=\"0\" Right=\"" + f(hw[0]) + "\" Bottom=\"" + f(hw[1]) + "\"/></Properties>"
                            + "<Link Self=\"" + id() + "\" LinkResourceURI=\"" + esc(file.toAbsolutePath().toUri().toString()) + "\"/></Image></Rectangle>";
                    po.shapes.add(x);
                    nImages++;
                } catch (Exception e) { warnings.add("image ignoree : " + e); }
            }
            String pt(double px, double py) {
                String s = sp(px, py);
                return "<PathPointType Anchor=\"" + s + "\" LeftDirection=\"" + s + "\" RightDirection=\"" + s + "\"/>";
            }
        }

        // ---------- images ----------
        Path saveImage(PStream im, double[] hw) throws IOException {
            Dict dd = im.d;
            int w = (int) pdf.num(dd.get("Width"), 0), h = (int) pdf.num(dd.get("Height"), 0);
            if (w <= 0 || h <= 0) return null;
            hw[0] = w; hw[1] = h;
            if (imageCache.containsKey(im)) return imageCache.get(im);
            Path result = null;
            try {
                result = writeImage(im, w, h);
            } finally { imageCache.put(im, result); }
            return result;
        }

        Path writeImage(PStream im, int w, int h) throws IOException {
            Dict dd = im.d;
            Decoded dc = pdf.decode(im);
            if (dc == null) { warnings.add("image dans un format de compression non gere"); return null; }
            Files.createDirectories(linksDir);
            if ("DCTDecode".equals(dc.stop)) {
                Path f = linksDir.resolve("img_" + (++imgCount) + ".jpg");
                Files.write(f, dc.data);
                return f;
            }
            if (dc.stop != null) { warnings.add("image " + dc.stop + " non geree"); return null; }
            if (Boolean.TRUE.equals(pdf.r(dd.get("ImageMask")))) return null;
            int bpc = (int) pdf.num(dd.get("BitsPerComponent"), 8);
            Object cs = pdf.r(dd.get("ColorSpace"));
            int comps = 0; byte[] palette = null; int palComps = 3;
            if (cs instanceof Name) comps = compsOf(((Name) cs).v);
            else if (cs instanceof List) {
                List<Object> l = pdf.arr(cs);
                String t = Pdf.nm(pdf.r(l.get(0)));
                if ("ICCBased".equals(t)) { Dict icc = pdf.d(l.get(1)); comps = icc == null ? 0 : (int) pdf.num(icc.get("N"), 0); }
                else if ("Indexed".equals(t) || "I".equals(t)) {
                    comps = 1;
                    Object base = pdf.r(l.get(1));
                    palComps = base instanceof Name ? compsOf(((Name) base).v) : 3;
                    if (palComps == 0) palComps = 3;
                    Object lk = pdf.r(l.get(3));
                    if (lk instanceof Str) palette = ((Str) lk).b;
                    else if (lk instanceof PStream) { Decoded pd = pdf.decode((PStream) lk); if (pd != null) palette = pd.data; }
                } else comps = compsOf(t == null ? "" : t);
            }
            if (comps == 0 || (bpc != 8)) { warnings.add("image (espace colorimetrique/profondeur) non geree"); return null; }
            byte[] px = dc.data;
            if (px.length < (long) w * h * comps) { warnings.add("image tronquee ignoree"); return null; }
            byte[] alpha = null;
            Dict sm = pdf.d(dd.get("SMask"));
            if (sm != null && pdf.r(dd.get("SMask")) instanceof PStream) {
                Decoded ad = pdf.decode((PStream) pdf.r(dd.get("SMask")));
                if (ad != null && ad.stop == null && (int) pdf.num(sm.get("Width"), 0) == w && (int) pdf.num(sm.get("Height"), 0) == h
                        && ad.data.length >= w * h) alpha = ad.data;
            }
            BufferedImage bi = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int i = (y * w + x) * comps, r, g, b;
                    if (palette != null) {
                        int idx = px[i] & 255;
                        int o = idx * palComps;
                        if (o + palComps > palette.length) { r = g = b = 0; }
                        else if (palComps == 1) { r = g = b = palette[o] & 255; }
                        else if (palComps == 4) { int[] q = cmykRgb(palette[o] & 255, palette[o + 1] & 255, palette[o + 2] & 255, palette[o + 3] & 255); r = q[0]; g = q[1]; b = q[2]; }
                        else { r = palette[o] & 255; g = palette[o + 1] & 255; b = palette[o + 2] & 255; }
                    } else if (comps == 1) { r = g = b = px[i] & 255; }
                    else if (comps == 3) { r = px[i] & 255; g = px[i + 1] & 255; b = px[i + 2] & 255; }
                    else { int[] q = cmykRgb(px[i] & 255, px[i + 1] & 255, px[i + 2] & 255, px[i + 3] & 255); r = q[0]; g = q[1]; b = q[2]; }
                    int a = alpha != null ? alpha[y * w + x] & 255 : 255;
                    bi.setRGB(x, y, (a << 24) | (r << 16) | (g << 8) | b);
                }
            }
            Path f = linksDir.resolve("img_" + (++imgCount) + ".png");
            ImageIO.write(bi, "png", f.toFile());
            return f;
        }
        static int compsOf(String n) {
            switch (n) {
                case "DeviceRGB": case "CalRGB": case "RGB": return 3;
                case "DeviceGray": case "CalGray": case "G": return 1;
                case "DeviceCMYK": case "CMYK": return 4;
                default: return 0;
            }
        }
        static int[] cmykRgb(int c, int m, int y, int k) {
            return new int[]{255 * (255 - c) * (255 - k) / 65025, 255 * (255 - m) * (255 - k) / 65025, 255 * (255 - y) * (255 - k) / 65025};
        }

        // =================================================================
        //  Mise en page : runs -> lignes -> blocs -> cadres de texte
        // =================================================================
        void layout(PageOut po) {
            List<Run> runs = new ArrayList<>(po.runs);
            if (System.getProperty("dbg") != null)
                for (Run r : runs) System.out.printf(Locale.ROOT, "RUN x0=%.1f x1=%.1f y=%.1f sz=%.1f [%s]%n", r.x0, r.x1, r.y, r.size, r.text);
            runs.sort(Comparator.comparingDouble((Run r) -> r.y).thenComparingDouble(r -> r.x0));
            List<List<Run>> lines = new ArrayList<>();
            for (Run r : runs) {
                List<Run> target = null;
                for (int i = lines.size() - 1; i >= 0 && i >= lines.size() - 60; i--) {
                    List<Run> l = lines.get(i);
                    if (Math.abs(l.get(0).y - r.y) < 0.3 * Math.max(r.size, l.get(0).size)) { target = l; break; }
                }
                if (target == null) { target = new ArrayList<>(); lines.add(target); }
                target.add(r);
            }
            List<Seg> segs = new ArrayList<>();
            for (List<Run> l : lines) {
                l.sort(Comparator.comparingDouble(r -> r.x0));
                Seg cur = null;
                Run prev = null;
                for (Run r : l) {
                    if (cur == null || r.x0 - prev.x1 > 1.5 * Math.max(r.size, prev.size)) {
                        cur = new Seg(); segs.add(cur);
                        cur.x0 = r.x0; cur.y = r.y; cur.size = r.size;
                    } else {
                        double gap = r.x0 - prev.x1;
                        boolean needSpace = gap > 0.15 * r.size && !prev.text.endsWith(" ") && !r.text.startsWith(" ");
                        if (needSpace) {
                            Run sp = new Run();
                            sp.text = " "; sp.fam = prev.fam; sp.sty = prev.sty; sp.size = prev.size; sp.color = prev.color;
                            sp.x0 = prev.x1; sp.x1 = r.x0; sp.y = prev.y;
                            cur.runs.add(sp);
                        }
                    }
                    cur.runs.add(r);
                    cur.x1 = r.x1;
                    cur.size = Math.max(cur.size, r.size);
                    prev = r;
                }
            }
            segs.sort(Comparator.comparingDouble((Seg s) -> s.y).thenComparingDouble(s -> s.x0));
            List<Block> blocks = new ArrayList<>();
            for (Seg s : segs) {
                Block best = null; double bestDy = 1e18;
                for (Block b : blocks) {
                    Seg last = b.lines.get(b.lines.size() - 1);
                    double dy = s.y - last.y;
                    if (dy < 0.5 * s.size || dy > 2.3 * Math.max(s.size, last.size)) continue;
                    if (Math.abs(s.size - last.size) > 0.2 * s.size) continue;
                    double ov = Math.min(s.x1, b.x1) - Math.max(s.x0, b.x0);
                    if (ov < 0.3 * Math.min(s.x1 - s.x0, b.x1 - b.x0)) continue;
                    if (b.lines.size() >= 2) {
                        double lead = last.y - b.lines.get(b.lines.size() - 2).y;
                        if (Math.abs(dy - lead) > 0.35 * lead + 1) continue;
                    }
                    if (dy < bestDy) { bestDy = dy; best = b; }
                }
                if (best == null) { best = new Block(); best.x0 = s.x0; best.x1 = s.x1; blocks.add(best); }
                best.lines.add(s);
                best.x0 = Math.min(best.x0, s.x0);
                best.x1 = Math.max(best.x1, s.x1);
            }
            for (Block b : blocks) emitFrame(po, b);
        }

        void emitFrame(PageOut po, Block b) {
            List<Seg> L = b.lines;
            Seg first = L.get(0);
            double size = first.size;
            double leading = 1.2 * size;
            if (L.size() > 1) {
                List<Double> dys = new ArrayList<>();
                for (int i = 1; i < L.size(); i++) dys.add(L.get(i).y - L.get(i - 1).y);
                Collections.sort(dys);
                leading = dys.get(dys.size() / 2);
            }
            double bw = b.x1 - b.x0;
            // alignement
            String just = "LeftAlign";
            if (!exact && L.size() >= 3) {
                boolean j = true;
                for (int i = 0; i < L.size() - 1; i++)
                    if (Math.abs(L.get(i).x1 - b.x1) > 0.02 * bw + 1 || Math.abs(L.get(i).x0 - b.x0) > size) j = false;
                if (j) just = "LeftJustified";
            }
            if (L.size() >= 2 && just.equals("LeftAlign")) {
                boolean ctr = true, rgt = true, lft = true;
                for (Seg s : L) {
                    if (Math.abs(((s.x0 + s.x1) / 2) - ((b.x0 + b.x1) / 2)) > 1.5) ctr = false;
                    if (Math.abs(s.x1 - b.x1) > 1.5) rgt = false;
                    if (Math.abs(s.x0 - b.x0) > 1.5) lft = false;
                }
                if (!lft && ctr) just = "CenterAlign";
                else if (!lft && rgt) just = "RightAlign";
            }
            // paragraphes
            List<List<Seg>> paras = new ArrayList<>();
            List<Seg> cur = new ArrayList<>();
            for (int i = 0; i < L.size(); i++) {
                if (i > 0 && !exact) {
                    Seg prev = L.get(i - 1), s = L.get(i);
                    boolean shortPrev = prev.x1 < b.x1 - 1.2 * size && !just.equals("CenterAlign");
                    boolean indent = s.x0 > b.x0 + 0.9 * size && s.x0 > prev.x0 + 0.9 * size && just.equals("LeftJustified");
                    if (shortPrev || indent) { paras.add(cur); cur = new ArrayList<>(); }
                } else if (i > 0 && exact) { /* un seul paragraphe, retours forces */ }
                cur.add(L.get(i));
            }
            paras.add(cur);

            double slack = 0.03 * bw + 3;
            double left = b.x0, width = bw + slack;
            if (just.equals("CenterAlign")) left -= slack / 2; else if (just.equals("RightAlign")) left -= slack;
            double fbo = 0.8 * size;
            double top = first.y - fbo;
            double height = (L.get(L.size() - 1).y - first.y) + fbo + leading * 0.6;

            StringBuilder xml = new StringBuilder();
            for (int pi = 0; pi < paras.size(); pi++) {
                List<Span> spans = new ArrayList<>();
                List<Seg> P = paras.get(pi);
                for (int li = 0; li < P.size(); li++) {
                    Seg s = P.get(li);
                    for (Run r : s.runs) addSpan(spans, r.text, r);
                    if (li < P.size() - 1) {
                        if (exact) addSpanLike(spans, "\u2028");
                        else {
                            Span lastSp = spans.get(spans.size() - 1);
                            String t = lastSp.text;
                            String nextText = P.get(li + 1).text();
                            if (t.matches("(?s).*[\\p{L}]-$") && !nextText.isEmpty() && Character.isLowerCase(nextText.charAt(0)))
                                lastSp.text = t.substring(0, t.length() - 1);
                            else if (!t.endsWith(" ")) addSpanLike(spans, " ");
                        }
                    }
                }
                xml.append("<ParagraphStyleRange AppliedParagraphStyle=\"ParagraphStyle/$ID/NormalParagraphStyle\" Justification=\"").append(just).append("\">");
                for (int k = 0; k < spans.size(); k++) {
                    Span sp = spans.get(k);
                    xml.append("<CharacterStyleRange AppliedCharacterStyle=\"CharacterStyle/$ID/[No character style]\" FontStyle=\"").append(esc(sp.sty))
                            .append("\" PointSize=\"").append(f(sp.size)).append("\" FillColor=\"").append(sp.color).append("\">");
                    xml.append("<Properties><Leading type=\"unit\">").append(f(leading)).append("</Leading><AppliedFont type=\"string\">")
                            .append(esc(sp.fam)).append("</AppliedFont></Properties>");
                    xml.append("<Content>").append(esc(sp.text)).append("</Content>");
                    if (k == spans.size() - 1 && pi < paras.size() - 1) xml.append("<Br/>");
                    xml.append("</CharacterStyleRange>");
                }
                xml.append("</ParagraphStyleRange>");
            }
            String storyId = id(), frameId = id();
            stories.put(storyId, "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                    + "<idPkg:Story xmlns:idPkg=\"http://ns.adobe.com/AdobeInDesign/idml/1.0/packaging\" DOMVersion=\"8.0\">"
                    + "<Story Self=\"" + storyId + "\" AppliedTOCStyle=\"n\" TrackChanges=\"false\" StoryTitle=\"$ID/\" AppliedNamedGrid=\"n\">"
                    + "<StoryPreference OpticalMarginAlignment=\"false\" OpticalMarginSize=\"12\" FrameType=\"TextFrameType\" StoryOrientation=\"Horizontal\" StoryDirection=\"LeftToRightDirection\"/>"
                    + xml + "</Story></idPkg:Story>");
            double x0 = left - po.w / 2, y0 = top - po.h / 2, x1 = x0 + width, y1 = y0 + height;
            po.frames.add("<TextFrame Self=\"" + frameId + "\" ParentStory=\"" + storyId + "\" PreviousTextFrame=\"n\" NextTextFrame=\"n\" "
                    + "ContentType=\"TextType\" ItemTransform=\"1 0 0 1 0 0\" ItemLayer=\"u_layer\">"
                    + "<Properties><PathGeometry><GeometryPathType PathOpen=\"false\"><PathPointArray>"
                    + anchor(x0, y0) + anchor(x0, y1) + anchor(x1, y1) + anchor(x1, y0)
                    + "</PathPointArray></GeometryPathType></PathGeometry></Properties>"
                    + "<TextFramePreference TextColumnCount=\"1\" FirstBaselineOffset=\"FixedHeight\" MinimumFirstBaselineOffset=\"" + f(fbo) + "\">"
                    + "<Properties><InsetSpacing type=\"list\"><ListItem type=\"unit\">0</ListItem><ListItem type=\"unit\">0</ListItem>"
                    + "<ListItem type=\"unit\">0</ListItem><ListItem type=\"unit\">0</ListItem></InsetSpacing></Properties></TextFramePreference></TextFrame>");
            nFrames++;
        }
        String anchor(double x, double y) {
            String s = f(x) + " " + f(y);
            return "<PathPointType Anchor=\"" + s + "\" LeftDirection=\"" + s + "\" RightDirection=\"" + s + "\"/>";
        }
        void addSpan(List<Span> spans, String text, Run r) {
            if (!spans.isEmpty()) {
                Span l = spans.get(spans.size() - 1);
                if (l.fam.equals(r.fam) && l.sty.equals(r.sty) && l.color.equals(r.color) && Math.abs(l.size - r.size) < 0.05) { l.text += text; return; }
            }
            Span s = new Span();
            s.text = text; s.fam = r.fam; s.sty = r.sty; s.color = r.color; s.size = Math.round(r.size * 100) / 100.0;
            spans.add(s);
        }
        void addSpanLike(List<Span> spans, String text) { spans.get(spans.size() - 1).text += text; }

        // =================================================================
        //  Ecriture du paquet IDML
        // =================================================================
        static final String NS = "xmlns:idPkg=\"http://ns.adobe.com/AdobeInDesign/idml/1.0/packaging\"";
        static final String HDR = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n";

        void writeIdml(List<PageOut> pages) throws IOException {
            Map<String, String> files = new LinkedHashMap<>();
            files.put("META-INF/container.xml", HDR + "<container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
                    + "<rootfiles><rootfile full-path=\"designmap.xml\" media-type=\"text/xml\"/></rootfiles></container>");
            PageOut p0 = pages.get(0);
            String master = "u_master";
            StringBuilder dm = new StringBuilder(HDR);
            dm.append("<?aid style=\"50\" type=\"document\" readerVersion=\"6.0\" featureSet=\"257\" product=\"8.0(370)\" ?>\n");
            dm.append("<Document ").append(NS).append(" DOMVersion=\"8.0\" Self=\"d\" StoryList=\"").append(String.join(" ", stories.keySet()))
                    .append("\" Name=\"").append(esc(out.getFileName().toString())).append("\" ZeroPoint=\"0 0\" ActiveLayer=\"u_layer\">");
            dm.append("<idPkg:Graphic src=\"Resources/Graphic.xml\"/><idPkg:Fonts src=\"Resources/Fonts.xml\"/>");
            dm.append("<idPkg:Styles src=\"Resources/Styles.xml\"/><idPkg:Preferences src=\"Resources/Preferences.xml\"/>");
            dm.append("<Layer Self=\"u_layer\" Name=\"Calque 1\" Visible=\"true\" Locked=\"false\" IgnoreWrap=\"false\" ShowGuides=\"true\" LockGuides=\"false\" UI=\"true\" Expendable=\"true\" Printable=\"true\"/>");
            dm.append("<idPkg:MasterSpread src=\"MasterSpreads/MasterSpread_").append(master).append(".xml\"/>");
            for (PageOut p : pages) dm.append("<idPkg:Spread src=\"Spreads/Spread_").append(p.spreadId).append(".xml\"/>");
            for (String sid : stories.keySet()) dm.append("<idPkg:Story src=\"Stories/Story_").append(sid).append(".xml\"/>");
            dm.append("</Document>");
            files.put("designmap.xml", dm.toString());

            files.put("Resources/Fonts.xml", HDR + "<idPkg:Fonts " + NS + " DOMVersion=\"8.0\"/>");
            StringBuilder gr = new StringBuilder(HDR);
            gr.append("<idPkg:Graphic ").append(NS).append(" DOMVersion=\"8.0\">");
            gr.append("<Color Self=\"Color/Black\" Model=\"Process\" Space=\"CMYK\" ColorValue=\"0 0 0 100\" Name=\"Black\" ColorEditable=\"false\" ColorRemovable=\"false\" Visible=\"true\"/>");
            gr.append("<Color Self=\"Color/Paper\" Model=\"Process\" Space=\"CMYK\" ColorValue=\"0 0 0 0\" Name=\"Paper\" ColorEditable=\"true\" ColorRemovable=\"false\" Visible=\"true\"/>");
            gr.append("<Swatch Self=\"Swatch/None\" Name=\"None\" ColorEditable=\"false\" ColorRemovable=\"false\" Visible=\"true\"/>");
            for (String c : colors.values()) gr.append(c);
            gr.append("</idPkg:Graphic>");
            files.put("Resources/Graphic.xml", gr.toString());
            files.put("Resources/Styles.xml", HDR + "<idPkg:Styles " + NS + " DOMVersion=\"8.0\">"
                    + "<RootCharacterStyleGroup Self=\"u_rcsg\"><CharacterStyle Self=\"CharacterStyle/$ID/[No character style]\" Imported=\"false\" KeyboardShortcut=\"0 0\" Name=\"$ID/[No character style]\"/></RootCharacterStyleGroup>"
                    + "<RootParagraphStyleGroup Self=\"u_rpsg\">"
                    + "<ParagraphStyle Self=\"ParagraphStyle/$ID/[No paragraph style]\" Name=\"$ID/[No paragraph style]\" Imported=\"false\" KeyboardShortcut=\"0 0\"/>"
                    + "<ParagraphStyle Self=\"ParagraphStyle/$ID/NormalParagraphStyle\" Name=\"$ID/NormalParagraphStyle\" Imported=\"false\" KeyboardShortcut=\"0 0\"/>"
                    + "</RootParagraphStyleGroup>"
                    + "<RootObjectStyleGroup Self=\"u_rosg\"><ObjectStyle Self=\"ObjectStyle/$ID/[None]\" Name=\"$ID/[None]\" KeyboardShortcut=\"0 0\"/></RootObjectStyleGroup>"
                    + "</idPkg:Styles>");
            files.put("Resources/Preferences.xml", HDR + "<idPkg:Preferences " + NS + " DOMVersion=\"8.0\">"
                    + "<DocumentPreference PageHeight=\"" + f(p0.h) + "\" PageWidth=\"" + f(p0.w) + "\" PagesPerDocument=\"" + pages.size()
                    + "\" FacingPages=\"false\" PageBinding=\"LeftToRight\"/>"
                    + "<ViewPreference HorizontalMeasurementUnits=\"Points\" VerticalMeasurementUnits=\"Points\"/></idPkg:Preferences>");
            files.put("MasterSpreads/MasterSpread_" + master + ".xml", HDR + "<idPkg:MasterSpread " + NS + " DOMVersion=\"8.0\">"
                    + "<MasterSpread Self=\"" + master + "\" Name=\"A-Master\" NamePrefix=\"A\" BaseName=\"Master\" PageCount=\"1\" ItemTransform=\"1 0 0 1 0 0\">"
                    + "<Page Self=\"u_masterpage\" GeometricBounds=\"0 0 " + f(p0.h) + " " + f(p0.w) + "\" ItemTransform=\"1 0 0 1 " + f(-p0.w / 2) + " " + f(-p0.h / 2) + "\" Name=\"A\"/>"
                    + "</MasterSpread></idPkg:MasterSpread>");
            int num = 0;
            for (PageOut p : pages) {
                num++;
                StringBuilder sx = new StringBuilder(HDR);
                sx.append("<idPkg:Spread ").append(NS).append(" DOMVersion=\"8.0\"><Spread Self=\"").append(p.spreadId)
                        .append("\" PageCount=\"1\" BindingLocation=\"0\" AllowPageShuffle=\"true\" ShowMasterItems=\"true\" ItemTransform=\"1 0 0 1 0 0\">");
                sx.append("<Page Self=\"").append(p.pageId).append("\" GeometricBounds=\"0 0 ").append(f(p.h)).append(' ').append(f(p.w))
                        .append("\" ItemTransform=\"1 0 0 1 ").append(f(-p.w / 2)).append(' ').append(f(-p.h / 2))
                        .append("\" Name=\"").append(num).append("\" AppliedMaster=\"").append(master).append("\"/>");
                for (String s : p.shapes) sx.append(s);
                for (String s : p.frames) sx.append(s);
                sx.append("</Spread></idPkg:Spread>");
                files.put("Spreads/Spread_" + p.spreadId + ".xml", sx.toString());
            }
            for (Map.Entry<String, String> e : stories.entrySet()) files.put("Stories/Story_" + e.getKey() + ".xml", e.getValue());

            if (out.getParent() != null) Files.createDirectories(out.getParent());
            try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(out))) {
                byte[] mt = "application/vnd.adobe.indesign-idml-package".getBytes(StandardCharsets.US_ASCII);
                ZipEntry m = new ZipEntry("mimetype");
                m.setMethod(ZipEntry.STORED); m.setSize(mt.length); m.setCompressedSize(mt.length);
                CRC32 crc = new CRC32(); crc.update(mt); m.setCrc(crc.getValue());
                z.putNextEntry(m); z.write(mt); z.closeEntry();
                for (Map.Entry<String, String> e : files.entrySet()) {
                    z.putNextEntry(new ZipEntry(e.getKey()));
                    z.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                    z.closeEntry();
                }
            }
        }
    }

    // =====================================================================
    //  Utilitaires
    // =====================================================================
    static double[] mul(double[] a, double[] b) {
        return new double[]{
            a[0] * b[0] + a[1] * b[2], a[0] * b[1] + a[1] * b[3],
            a[2] * b[0] + a[3] * b[2], a[2] * b[1] + a[3] * b[3],
            a[4] * b[0] + a[5] * b[2] + b[4], a[4] * b[1] + a[5] * b[3] + b[5]};
    }
    static String f(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return "0";
        String s = String.format(Locale.ROOT, "%.4f", v);
        if (s.indexOf('.') >= 0) s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        return s.equals("-0") ? "0" : s;
    }
    static String esc(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': sb.append("&amp;"); break;
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                case '"': sb.append("&quot;"); break;
                case '\u2028': sb.append("&#x2028;"); break;
                default:
                    if (c == 9 || c == 10 || c == 13 || (c >= 0x20 && c != 0xFFFE && c != 0xFFFF)) sb.append(c);
            }
        }
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        if (args.length == 0) {
            System.out.println("Usage : java Pdf2Idml.java document.pdf [sortie.idml] [--exact]");
            return;
        }
        Path in = Paths.get(args[0]);
        boolean exact = Arrays.asList(args).contains("--exact");
        Path out = null;
        if (args.length > 1 && !args[1].startsWith("--")) out = Paths.get(args[1]);
        String name = in.getFileName().toString();
        String lower = name.toLowerCase();
        if (lower.endsWith(".html") || lower.endsWith(".htm")) {
            System.out.println("Le HTML n'est pas converti directement : le JDK n'a pas de moteur de rendu web.\n"
                    + "Ouvre la page dans Chrome/Edge > Imprimer > Enregistrer au format PDF (marges : aucune, graphiques d'arriere-plan : coche),\n"
                    + "puis relance : java Pdf2Idml.java " + name.replaceAll("(?i)\\.html?$", ".pdf"));
            return;
        }
        if (out == null) out = in.resolveSibling(name.replaceAll("(?i)\\.pdf$", "") + ".idml");
        try {
            Pdf pdf = new Pdf(Files.readAllBytes(in));
            new Converter(pdf, exact, out).run();
        } catch (IOException e) {
            System.err.println("Erreur : " + e.getMessage());
            System.exit(1);
        }
    }
}
