package com.droiddeck.launcher.gameport.hook;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * READ hook/OBB-GAMES.md FIRST: the games seen, what each engine accepts, and the incidents. Update it with every change of this rule.
 *
 * The one rule that names a game's expansion files (OBB), shared by GamePort and by the hook in the game: both run this same code, so a decision is the same on
 * either side. It reads only the folder and the plan, never the history of older rules, so every state an older GamePort left converges on the update that brings it.
 *
 * Terms: C is the version code Android gives the installed package, V0 the one the game came with (`app.gameport.original_version_code`), P the installed package.
 *
 * 1. The engine sheet says, for each role (main, patch, overflowN), what number the engine puts in the name it opens: the version code it is given (VERSION), a number
 *    of its own (CONSTANT), none (NONE), or UNKNOWN (no form found, or two). It is read from the engine's library in the installed APK ([Formats]).
 * 2. A file of the folder is matched to a file of the plan by its shape (prefix, role, suffix) and its exact size; a content check settles a tie and catches a same-size
 *    update. An empty file never matches.
 * 3. APK and files must be of one build (the sizes an Unreal APK carries, the release file, Unity's GUID): otherwise nothing is renamed.
 * 4. The target follows the sheet (VERSION: C, CONSTANT: its number, NONE: no number) and P; an UNKNOWN role keeps the depot's name with V0 replaced by C, marked
 *    unconfirmed; a file of no known role keeps the depot's name with only the package replaced.
 * 5. Renames are atomic, a name in the way is set aside (never deleted), and nothing is deleted before every file is verified in place, and then only after a placement.
 * 10. In doubt, nothing is done and the journal says why.
 *
 * Plain Java without Android classes, so it is tested on a computer and compiled into the hook's dex as it is.
 */
public final class ObbRule {
    /** Added to a file set aside because it held a name another file has to take: the engines do not open it, and it is never deleted before a verified placement. */
    public static final String ASIDE = ".gameport-aside";
    /** One run at a time per game folder, whether GamePort or the hook runs it. */
    public static final String LOCK = ".gameport-obb.lock";
    /** A lock older than this was left by a run that was stopped. */
    static final long LOCK_STALE_MS = 10L * 60_000L;
    /** The confidence of an operation: the nature was read from the engine, or only the package changes, or the nature is unknown. */
    public static final String HIGH = "high";
    public static final String MEDIUM = "medium";
    public static final String UNCONFIRMED = "unconfirmed";

    private ObbRule() {}

    // ------------------------------------------------------------------------------------------------------------------------------------------------------------------
    // The engine sheet
    // ------------------------------------------------------------------------------------------------------------------------------------------------------------------

    public enum Kind { VERSION, CONSTANT, NONE, UNKNOWN }

    /** What number the engine puts in the name of one role. */
    public static final class Nature {
        public static final Nature VERSION = new Nature(Kind.VERSION, 0);
        public static final Nature NONE = new Nature(Kind.NONE, 0);
        public static final Nature UNKNOWN = new Nature(Kind.UNKNOWN, 0);

        public final Kind kind;
        public final long constant;

        private Nature(Kind kind, long constant) {
            this.kind = kind;
            this.constant = constant;
        }

        public static Nature constant(long number) {
            return new Nature(Kind.CONSTANT, number);
        }

        static Nature parse(String text) {
            if (text == null) return UNKNOWN;
            if (text.equals("VERSION")) return VERSION;
            if (text.equals("NONE")) return NONE;
            Matcher m = Pattern.compile("CONSTANT\\((\\d{1,18})\\)").matcher(text);
            return m.matches() ? constant(Long.parseLong(m.group(1))) : UNKNOWN;
        }

        @Override public boolean equals(Object o) {
            return o instanceof Nature && ((Nature) o).kind == kind && ((Nature) o).constant == constant;
        }

        @Override public int hashCode() {
            return kind.hashCode() * 31 + (int) constant;
        }

        @Override public String toString() {
            return kind == Kind.CONSTANT ? "CONSTANT(" + constant + ")" : kind.name();
        }
    }

    /** The format strings of an engine that name an expansion file: `main.%d.%s.obb`, `patch.0.%s.obb`, `overflow%d.%d.%s.obb`, Unity's `%s/main.%d.%s.obb`. */
    static final Pattern FORMAT = Pattern.compile("(?<![A-Za-z0-9])(?:%s/)?(main|patch|overflow(?:\\d{1,2}|%d))\\.(?:(%d|\\d{1,9})\\.)?%s\\.obb");

    /** The nature of each role, as the engine of the installed APK names its files. */
    public static final class Sheet {
        /** An engine that could not be read: every role is unknown. */
        public static final Sheet UNREAD = new Sheet("unknown", Collections.<String, Nature>emptyMap());
        /** The key under which a form for every overflow file is kept (`overflow%d.%d.%s.obb`). */
        static final String ANY_OVERFLOW = "overflow*";

        /** unreal, unity, other, or unknown. */
        public final String engine;
        private final TreeMap<String, Nature> roles;

        public Sheet(String engine, Map<String, Nature> roles) {
            this.engine = engine == null ? "unknown" : engine;
            this.roles = new TreeMap<>(roles);
        }

        public Nature of(String role) {
            Nature exact = roles.get(role);
            Nature any = role.startsWith("overflow") ? roles.get(ANY_OVERFLOW) : null;
            if (exact == null && any == null) return Nature.UNKNOWN;
            if (exact == null) return any;
            if (any == null) return exact;
            return exact.equals(any) ? exact : Nature.UNKNOWN;
        }

        /** The sheet built from the format strings found in the engine's library: one form per role gives its nature, none or two leave it unknown. */
        public static Sheet fromFormats(String engine, Collection<String> formats) {
            Map<String, Set<Nature>> found = new TreeMap<>();
            for (String format : formats) {
                Matcher m = FORMAT.matcher(format);
                if (!m.find()) continue;
                String role = m.group(1).equals("overflow%d") ? ANY_OVERFLOW : m.group(1);
                String number = m.group(2);
                Nature nature = number == null ? Nature.NONE : number.equals("%d") ? Nature.VERSION : Nature.constant(Long.parseLong(number));
                Set<Nature> set = found.get(role);
                if (set == null) found.put(role, set = new HashSet<>());
                set.add(nature);
            }
            Map<String, Nature> roles = new TreeMap<>();
            for (Map.Entry<String, Set<Nature>> e : found.entrySet()) roles.put(e.getKey(), e.getValue().size() == 1 ? e.getValue().iterator().next() : Nature.UNKNOWN);
            return new Sheet(engine, roles);
        }

        /** `engine=unreal;main=VERSION;patch=CONSTANT(0)`: how GamePort hands the sheet to the hook, and how a report shows it. */
        public String encode() {
            StringBuilder out = new StringBuilder("engine=").append(engine);
            for (Map.Entry<String, Nature> e : roles.entrySet()) out.append(';').append(e.getKey()).append('=').append(e.getValue());
            return out.toString();
        }

        public static Sheet decode(String text) {
            if (text == null || !text.startsWith("engine=")) return UNREAD;
            String[] parts = text.split(";");
            String engine = parts[0].substring("engine=".length());
            Map<String, Nature> roles = new TreeMap<>();
            for (int i = 1; i < parts.length; i++) {
                int eq = parts[i].indexOf('=');
                if (eq <= 0) continue;
                String role = parts[i].substring(0, eq);
                if (!role.matches("main|patch|overflow\\d{1,2}|overflow\\*")) continue;
                roles.put(role, Nature.parse(parts[i].substring(eq + 1)));
            }
            return new Sheet(engine, roles);
        }
    }

    /** Finds the format strings of expansion files in an engine's library, read as a stream (it can weigh 200 MB): UTF-16 (Unreal) and ASCII (Unity). */
    public static final class Formats {
        private static final int MAX_RUN = 128;

        private Formats() {}

        public static void scan(InputStream in, Set<String> found) throws IOException {
            scan(in, found, 64 * 1024);
        }

        static void scan(InputStream in, Set<String> found, int bufferSize) throws IOException {
            Run ascii = new Run();
            Run[] wide = {new Run(), new Run()};
            byte[] buffer = new byte[bufferSize];
            long position = 0;
            int previous = -1;
            int read;
            while ((read = in.read(buffer)) >= 0) {
                for (int i = 0; i < read; i++, position++) {
                    int b = buffer[i] & 0xff;
                    if (b >= 0x20 && b <= 0x7e) ascii.add((char) b);
                    else ascii.end(found);
                    if (previous >= 0) {
                        // The pair (previous, b) is one UTF-16 character of the strings that start at this parity.
                        Run lane = wide[(int) ((position - 1) & 1)];
                        if (b == 0 && previous >= 0x20 && previous <= 0x7e) lane.add((char) previous);
                        else lane.end(found);
                    }
                    previous = b;
                }
            }
            ascii.end(found);
            wide[0].end(found);
            wide[1].end(found);
        }

        /** The printable characters seen in a row; a run too long to be a format string is dropped. */
        private static final class Run {
            final StringBuilder text = new StringBuilder();
            boolean tooLong;

            void add(char c) {
                if (text.length() >= MAX_RUN) tooLong = true;
                else text.append(c);
            }

            void end(Set<String> found) {
                if (!tooLong && text.length() >= 10 && text.indexOf("obb") >= 0) {
                    Matcher m = FORMAT.matcher(text);
                    while (m.find()) found.add(m.group());
                }
                text.setLength(0);
                tooLong = false;
            }
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------------------------------------------
    // The plan
    // ------------------------------------------------------------------------------------------------------------------------------------------------------------------

    /** A piece of a file as Steam's manifest describes it: its place, its length and its checksum (Adler-32 started from 0, see [adler32Seed0]). */
    public static final class Chunk {
        public final long offset;
        public final int length;
        public final int adler;

        public Chunk(long offset, int length, int adler) {
            this.offset = offset;
            this.length = length;
            this.adler = adler;
        }
    }

    /** A file the depot puts in the game's folder: its name as published (relative to the folder), its size, and pieces to check its content by, when known. */
    public static final class PlanFile {
        public final String name;
        public final long size;
        public final List<Chunk> chunks;

        public PlanFile(String name, long size, List<Chunk> chunks) {
            this.name = name;
            this.size = size;
            this.chunks = chunks == null ? Collections.<Chunk>emptyList() : Collections.unmodifiableList(new ArrayList<>(chunks));
        }

        /** `size<TAB>name<TAB>offset:length:adler,...`. */
        public String encode() {
            StringBuilder out = new StringBuilder().append(size).append('\t').append(name).append('\t');
            for (int i = 0; i < chunks.size(); i++) {
                Chunk c = chunks.get(i);
                if (i > 0) out.append(',');
                out.append(c.offset).append(':').append(c.length).append(':').append(c.adler);
            }
            return out.toString();
        }

        public static PlanFile decode(String line) {
            try {
                String[] parts = line.split("\t", -1);
                if (parts.length < 2 || parts[1].isEmpty()) return null;
                List<Chunk> chunks = new ArrayList<>();
                if (parts.length > 2 && !parts[2].isEmpty()) {
                    for (String c : parts[2].split(",")) {
                        String[] f = c.split(":");
                        chunks.add(new Chunk(Long.parseLong(f[0]), Integer.parseInt(f[1]), Integer.parseInt(f[2])));
                    }
                }
                return new PlanFile(parts[1], Long.parseLong(parts[0]), chunks);
            } catch (RuntimeException e) {
                return null;
            }
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------------------------------------------
    // The decision
    // ------------------------------------------------------------------------------------------------------------------------------------------------------------------

    /** Everything the decision reads. */
    public static final class Input {
        Sheet sheet = Sheet.UNREAD;
        List<PlanFile> plan;
        String planSource;
        Map<String, Long> folder;
        long installedCode;
        long originalCode = -1;
        String packageName = "";
        List<String> otherPackages = new ArrayList<>();
        Set<Long> apkSizes;
        Boolean sameBuild;
        boolean cleanup;

        public Input sheet(Sheet sheet) {
            this.sheet = sheet == null ? Sheet.UNREAD : sheet;
            return this;
        }

        /** The files the depot puts in the folder, or null when not known: the folder itself is then taken as the plan. */
        public Input plan(List<PlanFile> plan, String source) {
            this.plan = plan == null ? null : new ArrayList<>(plan);
            this.planSource = source;
            return this;
        }

        /** The files of the folder (path to size, `/` between folders), or null when it cannot be listed. */
        public Input folder(Map<String, Long> folder) {
            this.folder = folder == null ? null : new TreeMap<>(folder);
            return this;
        }

        /** C and V0; V0 below zero when not known (taken as C). */
        public Input codes(long installed, long original) {
            this.installedCode = installed;
            this.originalCode = original;
            return this;
        }

        /** P, and the other names the files may carry (the one the game's APK declares when it is installed under GamePort's own). */
        public Input packages(String installed, Collection<String> others) {
            this.packageName = installed;
            this.otherPackages = new ArrayList<>();
            if (others != null) for (String o : others) if (o != null && !o.isEmpty() && !o.equals(installed) && !otherPackages.contains(o)) otherPackages.add(o);
            return this;
        }

        /** The sizes an Unreal APK carries in its code for the files it expects (null when not read). */
        public Input apkSizes(Set<Long> sizes) {
            this.apkSizes = sizes == null ? null : new HashSet<>(sizes);
            return this;
        }

        /** Whether the files are of the APK's build by another sign (release file, Unity GUID), or null when nothing tells. */
        public Input sameBuild(Boolean same) {
            this.sameBuild = same;
            return this;
        }

        /** True right after a placement: once every file is verified in place, the stale files of the same roles go. */
        public Input cleanup(boolean cleanup) {
            this.cleanup = cleanup;
            return this;
        }

        /**
         * The input as the hook of a game already patched must receive it: the hook carries the rule it was built with, and an older one refuses to rename when a size of the APK
         * is not in the folder (Red Matter 2). So the sizes are left out and the verdict GamePort reached is handed over: the same build, unless a release file or a GUID said
         * otherwise. The current rule gives the same operations with or without the sizes.
         */
        public Input forHook() {
            return copy().apkSizes(null).sameBuild(Boolean.FALSE.equals(sameBuild) ? Boolean.FALSE : Boolean.TRUE);
        }

        public Input copy() {
            Input c = new Input().sheet(sheet).plan(plan, planSource).folder(folder).codes(installedCode, originalCode).packages(packageName, otherPackages)
                    .apkSizes(apkSizes).sameBuild(sameBuild).cleanup(cleanup);
            return c;
        }

        /** The plan, or null when none is known. */
        public List<PlanFile> plan() {
            return plan == null ? null : Collections.unmodifiableList(plan);
        }

        /**
         * The written form GamePort hands to the hook (one item per line, fields separated by tabs). The folder and the cleanup are not part of it: each side lists its
         * own folder, and the hook never deletes.
         */
        public String encode() {
            StringBuilder out = new StringBuilder();
            out.append("sheet\t").append(sheet.encode()).append('\n');
            out.append("codes\t").append(installedCode).append('\t').append(originalCode).append('\n');
            out.append("package\t").append(packageName);
            for (String o : otherPackages) out.append('\t').append(o);
            out.append('\n');
            if (apkSizes != null) {
                out.append("apksizes");
                for (Long size : new TreeSet<>(apkSizes)) out.append('\t').append(size);
                out.append('\n');
            }
            if (sameBuild != null) out.append("samebuild\t").append(sameBuild).append('\n');
            if (plan != null) {
                out.append("plan\t").append(planSource == null ? "" : planSource).append('\n');
                for (PlanFile f : plan) out.append("file\t").append(f.encode()).append('\n');
            }
            return out.toString();
        }

        /** Reads [encode]'s form; null when it is not that form (an older or newer GamePort), so the hook then does nothing. */
        public static Input decode(String text) {
            if (text == null) return null;
            try {
                Input in = new Input();
                boolean sheetSeen = false, codesSeen = false, packageSeen = false;
                List<PlanFile> plan = null;
                String source = null;
                for (String line : text.split("\n")) {
                    if (line.isEmpty()) continue;
                    int tab = line.indexOf('\t');
                    String key = tab < 0 ? line : line.substring(0, tab);
                    String rest = tab < 0 ? "" : line.substring(tab + 1);
                    if (key.equals("sheet")) {
                        in.sheet(Sheet.decode(rest));
                        sheetSeen = true;
                    } else if (key.equals("codes")) {
                        String[] f = rest.split("\t");
                        in.codes(Long.parseLong(f[0]), Long.parseLong(f[1]));
                        codesSeen = true;
                    } else if (key.equals("package")) {
                        String[] f = rest.split("\t");
                        if (f[0].isEmpty()) return null;
                        List<String> others = new ArrayList<>();
                        for (int i = 1; i < f.length; i++) others.add(f[i]);
                        in.packages(f[0], others);
                        packageSeen = true;
                    } else if (key.equals("apksizes")) {
                        Set<Long> sizes = new HashSet<>();
                        if (!rest.isEmpty()) for (String f : rest.split("\t")) sizes.add(Long.parseLong(f));
                        in.apkSizes(sizes);
                    } else if (key.equals("samebuild")) {
                        in.sameBuild(Boolean.valueOf(rest));
                    } else if (key.equals("plan")) {
                        plan = new ArrayList<>();
                        source = rest.isEmpty() ? null : rest;
                    } else if (key.equals("file")) {
                        PlanFile f = PlanFile.decode(rest);
                        if (f == null || plan == null) return null;
                        plan.add(f);
                    }
                }
                if (!sheetSeen || !codesSeen || !packageSeen) return null;
                return in.plan(plan, source);
            } catch (RuntimeException e) {
                return null;
            }
        }

        long v0() {
            return originalCode < 0 ? installedCode : originalCode;
        }

        List<String> aliases() {
            List<String> all = new ArrayList<>();
            all.add(packageName);
            all.addAll(otherPackages);
            return all;
        }
    }

    /** Tells whether a file of the folder holds the content of a plan file: TRUE, FALSE, or null when it cannot tell (no pieces known, the file cannot be read). */
    public interface ContentCheck {
        Boolean same(String name, PlanFile file);
    }

    public enum OpType { RENAME, ASIDE, DELETE }

    /** One operation on the folder, with the size [from] must still have when it is done, why, and how sure the rule is. */
    public static final class Op {
        public final OpType type;
        public final String from;
        public final String to;
        public final long size;
        public final String reason;
        public final String confidence;

        Op(OpType type, String from, String to, long size, String reason, String confidence) {
            this.type = type;
            this.from = from;
            this.to = to;
            this.size = size;
            this.reason = reason;
            this.confidence = confidence;
        }

        @Override public String toString() {
            return type + " " + from + (to == null ? "" : " -> " + to) + " (" + reason + "; confidence " + confidence + ")";
        }
    }

    /** What the rule decided, and the journal a report carries. */
    public static final class Decision {
        public final List<Op> ops = new ArrayList<>();
        public final List<PlanFile> missing = new ArrayList<>();
        /** paired, unconfirmed or mismatch. */
        public String pairing = "unconfirmed";
        public int doubts;
        final List<String> lines = new ArrayList<>();
        String head = "";

        public boolean healthy() {
            return ops.isEmpty() && missing.isEmpty() && doubts == 0 && !"mismatch".equals(pairing);
        }

        public String journal() {
            StringBuilder out = new StringBuilder(head);
            for (String line : lines) out.append(line).append('\n');
            if (!ops.isEmpty()) {
                out.append("operations:\n");
                for (Op op : ops) out.append("  ").append(op).append('\n');
            } else {
                out.append("operations: none\n");
            }
            if (!missing.isEmpty()) {
                out.append("missing: ");
                for (int i = 0; i < missing.size(); i++) out.append(i == 0 ? "" : ", ").append(missing.get(i).name);
                out.append('\n');
            }
            return out.toString();
        }
    }

    /** A name of the folder or of the plan, read: the shape that a renaming keeps, and the number and package that follow. */
    static final class Name {
        String prefix = "";
        String role;
        Long number;
        String suffix = "";
        boolean own;

        String key() {
            return role == null ? null : (own ? "" : prefix) + "|" + role + "|" + (own ? "" : suffix);
        }
    }

    private static String alternatives(List<String> packages) {
        List<String> sorted = new ArrayList<>(packages);
        // The longest first, so a package that extends another is not cut short.
        Collections.sort(sorted, new Comparator<String>() {
            @Override public int compare(String a, String b) {
                return b.length() - a.length();
            }
        });
        StringBuilder alt = new StringBuilder();
        for (String p : sorted) {
            if (p == null || p.isEmpty()) continue;
            alt.append(alt.length() == 0 ? "" : "|").append(Pattern.quote(p));
        }
        return alt.length() == 0 ? "(?!)" : alt.toString();
    }

    static String withoutTechnical(String name) {
        String n = name;
        while (n.endsWith(ASIDE)) n = n.substring(0, n.length() - ASIDE.length());
        return n;
    }

    /** Reads [name]; null for a name in a folder. A name of no known role has a null role. */
    static Name parse(String name, List<String> packages) {
        String base = withoutTechnical(name);
        if (base.indexOf('/') >= 0) return null;
        String alt = alternatives(packages);
        Name n = new Name();
        Matcher m = Pattern.compile("(main|patch|overflow\\d{1,2})(?:\\.(\\d{1,18}))?\\.(" + alt + ")\\.obb(\\.[A-Za-z0-9_]+)?").matcher(base);
        if (m.matches()) {
            n.role = m.group(1);
            n.number = m.group(2) == null ? null : Long.valueOf(m.group(2));
            n.suffix = m.group(4) == null ? "" : m.group(4);
            return n;
        }
        m = Pattern.compile("(.+)\\.(main|patch|overflow\\d{1,2})\\.(" + alt + ")\\.obb(\\.[A-Za-z0-9_]+)?").matcher(base);
        if (m.matches()) {
            n.prefix = m.group(1);
            n.role = m.group(2);
            n.suffix = m.group(4) == null ? "" : m.group(4);
            return n;
        }
        // A depot that publishes the file under a name of its own (`<game>.main.obb`), which no engine opens as it is.
        m = Pattern.compile("(?:.*[._-])?(main|patch)\\.obb", Pattern.CASE_INSENSITIVE).matcher(base);
        if (m.matches()) {
            n.role = m.group(1).toLowerCase(java.util.Locale.ROOT);
            n.own = true;
            return n;
        }
        return n;
    }

    /** A name of no known role with every package it carries replaced by [replacement] (a dot-separated part equal to a package). */
    static String replacePackage(String name, List<String> packages, String replacement) {
        return Pattern.compile("(?<=^|\\.)(?:" + alternatives(packages) + ")(?=\\.|$)").matcher(name).replaceAll(Matcher.quoteReplacement(replacement));
    }

    /** The shape a renaming keeps: prefix, role and suffix; for a name of no known role, the name itself with its package left out. */
    static String shapeOf(String name, List<String> packages) {
        String base = withoutTechnical(name);
        Name n = parse(base, packages);
        if (n == null) return "path:" + base;
        if (n.role != null) return n.key();
        return "free:" + replacePackage(base, packages, "\u0001");
    }

    /** Where a plan file must be, and why. */
    static final class Target {
        final PlanFile file;
        final String name;
        final String reason;
        final String confidence;
        final String nature;

        Target(PlanFile file, String name, String reason, String confidence, String nature) {
            this.file = file;
            this.name = name;
            this.reason = reason;
            this.confidence = confidence;
            this.nature = nature;
        }
    }

    static Target targetOf(PlanFile file, Input in) {
        List<String> aliases = in.aliases();
        String p = in.packageName;
        long c = in.installedCode;
        Name n = parse(file.name, aliases);
        if (n == null) return new Target(file, file.name, "kept in a folder: placed as published", HIGH, "-");
        if (n.role == null) {
            String to = replacePackage(file.name, aliases, p);
            return new Target(file, to, to.equals(file.name) ? "no known role: kept as published" : "no known role: only the package follows the installed one", MEDIUM, "-");
        }
        if (!n.own && !n.prefix.isEmpty()) {
            return new Target(file, n.prefix + "." + n.role + "." + p + ".obb" + n.suffix, "asset pack: only the package follows the installed one", MEDIUM, "-");
        }
        Nature nature = in.sheet.of(n.role);
        String suffix = n.own ? "" : n.suffix;
        switch (nature.kind) {
            case VERSION:
                return new Target(file, n.role + "." + c + "." + p + ".obb" + suffix, "the engine opens " + n.role + ".<version code>: C", HIGH, nature.toString());
            case CONSTANT:
                return new Target(file, n.role + "." + nature.constant + "." + p + ".obb" + suffix, "the engine opens " + n.role + "." + nature.constant + " whatever the version", HIGH, nature.toString());
            case NONE:
                return new Target(file, n.role + "." + p + ".obb" + suffix, "the engine opens " + n.role + " without a number", HIGH, nature.toString());
            default:
                if (n.own) return new Target(file, file.name, "unknown nature: the depot's own name is kept", UNCONFIRMED, nature.toString());
                Long number = n.number == null ? null : n.number == in.v0() ? Long.valueOf(c) : n.number;
                return new Target(file, n.role + (number == null ? "" : "." + number) + "." + p + ".obb" + suffix,
                        "unknown nature: the depot's name, with V0 replaced by C and any other number kept", UNCONFIRMED, nature.toString());
        }
    }

    /** The folder taken as the plan when none is known: one file per shape, or the one the APK's sizes (or its name) single out. */
    static List<PlanFile> planFromFolder(Input in, Decision d) {
        List<String> aliases = in.aliases();
        Map<String, List<String>> byShape = new TreeMap<>();
        for (Map.Entry<String, Long> e : in.folder.entrySet()) {
            String name = e.getKey();
            if (name.endsWith(ASIDE) || name.indexOf('/') >= 0 || e.getValue() <= 0) continue;
            Name n = parse(name, aliases);
            if (n == null) continue;
            if (n.role == null && replacePackage(name, aliases, in.packageName).equals(name)) continue;
            String shape = shapeOf(name, aliases);
            List<String> list = byShape.get(shape);
            if (list == null) byShape.put(shape, list = new ArrayList<>());
            list.add(name);
        }
        List<PlanFile> plan = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : byShape.entrySet()) {
            List<String> names = e.getValue();
            String chosen = null;
            if (names.size() == 1) chosen = names.get(0);
            if (chosen == null && in.apkSizes != null) {
                List<String> known = new ArrayList<>();
                for (String n : names) if (in.apkSizes.contains(in.folder.get(n))) known.add(n);
                if (known.size() == 1) chosen = known.get(0);
            }
            if (chosen == null) {
                List<String> placed = new ArrayList<>();
                for (String n : names) if (targetOf(new PlanFile(n, in.folder.get(n), null), in).name.equals(n)) placed.add(n);
                if (placed.size() == 1) chosen = placed.get(0);
            }
            if (chosen == null) {
                d.doubts++;
                d.lines.add("doubt: several files of one part and nothing to choose between them: " + names);
                continue;
            }
            plan.add(new PlanFile(chosen, in.folder.get(chosen), null));
        }
        return plan;
    }

    /**
     * Whether the main and patch files of the folder hold what the plan lists: FALSE when one of them is of the plan's size and its content is not the plan's (another
     * build), TRUE when every one that could be checked is, null when nothing could be checked (no pieces in the plan, or no check).
     */
    private static Boolean contentVerdict(Input in, List<PlanFile> plan, List<String> aliases, ContentCheck check) {
        if (check == null || in.folder == null) return null;
        boolean any = false;
        for (PlanFile file : plan) {
            if (file.chunks.isEmpty() || !isMainOrPatch(file, aliases)) continue;
            String shape = shapeOf(file.name, aliases);
            for (Map.Entry<String, Long> e : in.folder.entrySet()) {
                if (e.getValue() != file.size || e.getKey().endsWith(ASIDE) || e.getKey().indexOf('/') >= 0) continue;
                Name n = parse(e.getKey(), aliases);
                if (n == null || !shapeOf(e.getKey(), aliases).equals(shape)) continue;
                Boolean same = check.same(e.getKey(), file);
                if (same == null) continue;
                if (!same) return Boolean.FALSE;
                any = true;
            }
        }
        return any ? Boolean.TRUE : null;
    }

    private static boolean isMainOrPatch(PlanFile file, List<String> aliases) {
        Name n = parse(file.name, aliases);
        return n != null && n.role != null && n.prefix.isEmpty() && (n.role.equals("main") || n.role.equals("patch"));
    }

    /** The decision for [in]: pure, it reads nothing but its arguments (and the files through [check]). */
    public static Decision decide(Input in, ContentCheck check) {
        Decision d = new Decision();
        List<String> aliases = in.aliases();
        StringBuilder head = new StringBuilder();
        head.append("engine sheet: ").append(in.sheet.encode()).append('\n');
        head.append("C=").append(in.installedCode).append(" V0=").append(in.originalCode < 0 ? "unknown" : String.valueOf(in.originalCode)).append(" P=").append(in.packageName);
        if (!in.otherPackages.isEmpty()) head.append(" also ").append(in.otherPackages);
        head.append('\n');
        if (in.folder == null) {
            head.append("folder: cannot be listed\n");
            d.head = head.toString();
            d.lines.add("nothing decided: the folder cannot be listed");
            return d;
        }
        head.append("folder (").append(in.folder.size()).append("):\n");
        for (Map.Entry<String, Long> e : in.folder.entrySet()) head.append("  ").append(e.getKey()).append(' ').append(e.getValue()).append('\n');
        List<PlanFile> plan = in.plan;
        String source = in.planSource == null ? "stored" : in.planSource;
        if (plan == null) {
            plan = planFromFolder(in, d);
            source = "folder";
        }
        head.append("plan (").append(source).append(", ").append(plan.size()).append("):\n");
        List<Target> targets = new ArrayList<>();
        for (PlanFile file : plan) {
            Target t = targetOf(file, in);
            targets.add(t);
            head.append("  ").append(file.name).append(' ').append(file.size).append(" -> ").append(t.name).append(" [").append(t.nature).append("]")
                    .append(file.chunks.isEmpty() ? "" : " (" + file.chunks.size() + " piece(s) to check)").append('\n');
        }
        if (in.apkSizes != null) head.append("sizes the APK carries: ").append(in.apkSizes.size()).append('\n');
        if (in.sameBuild != null) head.append("same build by the release file or GUID: ").append(in.sameBuild).append('\n');
        d.head = head.toString();

        // 3. Pairing.
        String why;
        if (Boolean.FALSE.equals(in.sameBuild)) {
            d.pairing = "mismatch";
            why = "the release file or the GUID belongs to another build";
        } else if (in.apkSizes != null && !in.apkSizes.isEmpty() && "unreal".equals(in.sheet.engine)) {
            int found = 0;
            List<String> unknown = new ArrayList<>();
            for (PlanFile file : plan) {
                if (!isMainOrPatch(file, aliases)) continue;
                if (in.apkSizes.contains(file.size)) found++;
                else unknown.add(file.name + " " + file.size);
            }
            if (found > 0 && unknown.isEmpty()) {
                d.pairing = "paired";
                why = "every main and patch size is one the APK carries";
            } else {
                // A size in the APK is a hint, never a proof of another build: Red Matter 2 carries 2779543833 for a main of 2779543830 bytes and its engine never checks
                // sizes (see hook/OBB-GAMES.md). Only the release file or the GUID may say "mismatch"; a gap leaves the pairing unconfirmed and renames, deleting nothing.
                // What can tell is the content: the pieces of the stored plan checked against the file (the depot's own list of the build the APK came from).
                Boolean byContent = contentVerdict(in, plan, aliases, check);
                if (Boolean.FALSE.equals(byContent)) {
                    d.pairing = "mismatch";
                    why = "the content of a main or patch file is not the one the build's plan lists";
                } else {
                    d.pairing = Boolean.TRUE.equals(byContent) || Boolean.TRUE.equals(in.sameBuild) ? "paired" : "unconfirmed";
                    why = (found > 0 ? "the APK does not carry the size of " + unknown : "the APK carries none of the sizes") + ", which does not tell two builds apart"
                            + (Boolean.TRUE.equals(byContent) ? "; the content matches the plan" : "");
                }
            }
        } else if (Boolean.TRUE.equals(in.sameBuild)) {
            d.pairing = "paired";
            why = "the release file or the GUID";
        } else {
            why = "nothing tells";
        }
        d.lines.add("pairing: " + d.pairing + " (" + why + ")");
        if ("mismatch".equals(d.pairing)) {
            d.lines.add("nothing renamed: the files and the APK are of two builds, the builds have to be aligned first");
            return d;
        }

        // Two plan files that would take one name: a doubt for both.
        Map<String, Integer> count = new HashMap<>();
        for (Target t : targets) count.put(t.name, count.containsKey(t.name) ? count.get(t.name) + 1 : 1);
        TreeMap<String, Long> state = new TreeMap<>(in.folder);
        Set<String> used = new HashSet<>();
        List<Target> pending = new ArrayList<>();
        Set<String> satisfiedNames = new HashSet<>();
        for (Target t : targets) {
            if (count.get(t.name) > 1) {
                d.doubts++;
                d.lines.add("doubt: two files of the plan would take the name " + t.name);
                continue;
            }
            Long size = state.get(t.name);
            if (size != null && size == t.file.size && size > 0) {
                Boolean same = check == null ? null : check.same(t.name, t.file);
                if (!Boolean.FALSE.equals(same)) {
                    used.add(t.name);
                    satisfiedNames.add(t.name);
                    d.lines.add("in place: " + t.name + " (" + (same == null ? "name and size" : "name, size and content") + ")");
                    continue;
                }
                d.lines.add("same name and size but another content: " + t.name);
            }
            pending.add(t);
        }
        Collections.sort(pending, new Comparator<Target>() {
            @Override public int compare(Target a, Target b) {
                return a.name.compareTo(b.name);
            }
        });
        for (Target t : pending) {
            String shape = shapeOf(t.file.name, aliases);
            List<String> candidates = new ArrayList<>();
            for (Map.Entry<String, Long> e : state.entrySet()) {
                String name = e.getKey();
                if (name.equals(t.name) || used.contains(name) || e.getValue() <= 0 || e.getValue() != t.file.size) continue;
                if (!shape.equals(shapeOf(name, aliases))) continue;
                candidates.add(name);
            }
            if (check != null && !candidates.isEmpty()) {
                List<String> same = new ArrayList<>(), unknown = new ArrayList<>();
                for (String c : candidates) {
                    Boolean s = check.same(c, t.file);
                    if (Boolean.TRUE.equals(s)) same.add(c);
                    else if (s == null) unknown.add(c);
                }
                // Several files with the verified content are copies of one another: any of them will do.
                if (!same.isEmpty()) candidates = Collections.singletonList(same.get(0));
                else candidates = unknown;
            }
            if (candidates.size() > 1) {
                d.doubts++;
                d.lines.add("doubt: " + candidates.size() + " files could be " + t.name + " and nothing tells them apart: " + candidates);
                continue;
            }
            if (candidates.isEmpty()) {
                d.missing.add(t.file);
                d.lines.add("missing: " + t.file.name + " (" + t.file.size + " bytes) is nowhere in the folder");
                continue;
            }
            String from = candidates.get(0);
            Long occupant = state.get(t.name);
            if (occupant != null) {
                String aside = t.name + ASIDE;
                while (state.containsKey(aside)) aside = aside + ASIDE;
                d.ops.add(new Op(OpType.ASIDE, t.name, aside, occupant, "the name is held by a file that is not " + t.file.name, t.confidence));
                state.put(aside, state.remove(t.name));
            }
            d.ops.add(new Op(OpType.RENAME, from, t.name, state.get(from), t.reason, t.confidence));
            state.put(t.name, state.remove(from));
            used.add(t.name);
        }

        if (in.cleanup && d.missing.isEmpty() && d.doubts == 0) {
            Set<String> shapes = new HashSet<>();
            Set<String> targetNames = new HashSet<>();
            for (Target t : targets) {
                targetNames.add(t.name);
                Name n = parse(t.file.name, aliases);
                if (n != null && n.role != null) shapes.add(n.key());
            }
            for (Map.Entry<String, Long> e : state.entrySet()) {
                String name = e.getKey();
                if (targetNames.contains(name)) continue;
                Name n = parse(name, aliases);
                if (n == null || n.role == null || !shapes.contains(n.key())) continue;
                d.ops.add(new Op(OpType.DELETE, name, null, e.getValue(), "a stale file of a part that is verified in place", HIGH));
            }
        }
        return d;
    }

    // ------------------------------------------------------------------------------------------------------------------------------------------------------------------
    // Execution
    // ------------------------------------------------------------------------------------------------------------------------------------------------------------------

    /** The game's folder, as the side that runs the rule sees it. */
    public interface Fs {
        /** Name to size (`/` between folders), hidden files and copies under way (`.part`) left out; null when the folder cannot be listed. */
        Map<String, Long> list();

        boolean exists(String name);

        long size(String name);

        /** An atomic rename that never replaces a file. */
        boolean rename(String from, String to);

        boolean delete(String name);

        boolean lock();

        void unlock();
    }

    /** What a run did. */
    public static final class Outcome {
        public final Decision decision;
        public final List<Op> done;
        public final List<Op> deletions;
        public final boolean stopped;
        public final String journal;

        Outcome(Decision decision, List<Op> done, List<Op> deletions, boolean stopped, String journal) {
            this.decision = decision;
            this.done = done;
            this.deletions = deletions;
            this.stopped = stopped;
            this.journal = journal;
        }
    }

    /** What an automatic download may fetch among a decision's missing files, and why each other one is left. */
    public static final class Repair {
        public final List<PlanFile> allowed = new ArrayList<>();
        public final List<String> refused = new ArrayList<>();

        public String journal() {
            StringBuilder out = new StringBuilder("automatic download (plan " + (recorded ? "recorded at the install" : "read after the fact") + "): ");
            if (allowed.isEmpty()) out.append("nothing");
            for (int i = 0; i < allowed.size(); i++) out.append(i == 0 ? "" : ", ").append(allowed.get(i).name);
            out.append('\n');
            for (String line : refused) out.append("  not fetched: ").append(line).append('\n');
            return out.toString();
        }

        boolean recorded;
    }

    /** Above this many missing files, a plan read after the fact that misses most of itself is taken for the wrong plan, not for a folder to fill. */
    private static final int FEW_MISSING = 2;

    /**
     * Which missing files of [d] GamePort may download by itself.
     * A file is never fetched while a non-empty file of the same part (same name, or same prefix, role and suffix) is in the folder: the build recorded for a game is not
     * always the build of its files (a game installed before builds were recorded is taken as current), so a size difference alone proves nothing and replaces nothing.
     * A plan read from Steam after the fact ([recorded] false) also fetches only a part the engine names itself (`main`, `patch`, `overflowN`, not an asset pack nor a
     * free name) whose nature the engine sheet tells, and nothing at all when most of it is missing from a folder that holds the rest.
     * Nothing either on a doubt, on files of another build, without a plan, or when the folder cannot be listed.
     */
    public static Repair repairable(Input in, Decision d, boolean recorded) {
        Repair r = new Repair();
        r.recorded = recorded;
        if (d.missing.isEmpty()) return r;
        String all = null;
        if (in.folder == null) all = "the folder cannot be listed";
        else if (in.plan == null) all = "no plan of the build is known";
        else if ("mismatch".equals(d.pairing)) all = "the files and the APK are of two builds";
        else if (d.doubts > 0) all = "the rule has a doubt";
        else if (!recorded && d.missing.size() > FEW_MISSING && d.missing.size() * 2 > in.plan.size() && d.missing.size() < in.plan.size()) {
            all = "most of the plan read from Steam (" + d.missing.size() + " of " + in.plan.size() + ") is missing from a folder that holds the rest: it is not the plan of these files";
        }
        if (all != null) {
            for (PlanFile f : d.missing) r.refused.add(f.name + ": " + all);
            return r;
        }
        List<String> aliases = in.aliases();
        for (PlanFile f : d.missing) {
            Name n = parse(f.name, aliases);
            if (!recorded) {
                if (n == null || n.role == null || (!n.own && !n.prefix.isEmpty()) || !n.suffix.isEmpty()) {
                    r.refused.add(f.name + ": not a part the engine names, and the plan was read after the fact");
                    continue;
                }
                if (in.sheet.of(n.role).kind == Kind.UNKNOWN) {
                    r.refused.add(f.name + ": the engine's name for this part is not known, and the plan was read after the fact");
                    continue;
                }
            }
            String shape = shapeOf(f.name, aliases);
            String target = targetOf(f, in).name;
            String occupant = null;
            for (Map.Entry<String, Long> e : in.folder.entrySet()) {
                if (e.getValue() <= 0) continue;
                if (e.getKey().equals(target) || e.getKey().equals(f.name) || shape.equals(shapeOf(e.getKey(), aliases))) {
                    occupant = e.getKey() + " (" + e.getValue() + " bytes)";
                    break;
                }
            }
            if (occupant != null) {
                r.refused.add(f.name + ": " + occupant + " is there for this part with another size or content; the recorded build may not be the build of the files, so it is not replaced");
                continue;
            }
            r.allowed.add(f);
        }
        return r;
    }

    /**
     * Lists the folder, decides and does it, under the folder's lock. An operation whose file has changed since the listing stops the run (the next run decides again on
     * what is there). After a placement ([Input.cleanup]), the folder is listed and decided again, and the stale files go only when that second look finds every file in
     * place: nothing is deleted before a full verification.
     */
    public static Outcome run(Input input, ContentCheck check, Fs fs) {
        Map<String, Long> listed = fs.list();
        Input in = input.copy().folder(listed);
        List<Op> done = new ArrayList<>();
        List<Op> deletions = new ArrayList<>();
        if (listed == null) {
            Decision d = decide(in, check);
            return new Outcome(d, done, deletions, false, d.journal());
        }
        if (!fs.lock()) {
            Decision d = decide(in, check);
            return new Outcome(d, done, deletions, true, d.journal() + "not done: the folder is held by another run, or cannot be written\n");
        }
        try {
            Decision d = decide(in, check);
            boolean stopped = false;
            StringBuilder notes = new StringBuilder();
            for (Op op : d.ops) {
                if (op.type == OpType.DELETE) continue;
                if (!fs.exists(op.from) || fs.size(op.from) != op.size || fs.exists(op.to)) {
                    stopped = true;
                    notes.append("stopped before ").append(op.type).append(' ').append(op.from).append(": the folder changed\n");
                    break;
                }
                if (!fs.rename(op.from, op.to)) {
                    stopped = true;
                    notes.append("stopped: ").append(op.from).append(" could not be renamed\n");
                    break;
                }
                done.add(op);
            }
            if (!stopped && in.cleanup) {
                Decision verified = decide(input.copy().folder(fs.list()), check);
                boolean onlyDeletes = verified.missing.isEmpty() && verified.doubts == 0 && !"mismatch".equals(verified.pairing);
                for (Op op : verified.ops) if (op.type != OpType.DELETE) onlyDeletes = false;
                if (onlyDeletes) {
                    for (Op op : verified.ops) {
                        if (fs.exists(op.from) && fs.size(op.from) == op.size && fs.delete(op.from)) deletions.add(op);
                    }
                } else if (!verified.ops.isEmpty() || !verified.missing.isEmpty()) {
                    notes.append("nothing deleted: the second look does not find every file in place\n");
                }
            }
            notes.append("done: ").append(done.size()).append(" of ").append(countNonDeletes(d)).append(" operation(s)");
            if (!deletions.isEmpty()) notes.append(", ").append(deletions.size()).append(" stale file(s) deleted after verification");
            notes.append('\n');
            return new Outcome(d, done, deletions, stopped, d.journal() + notes);
        } finally {
            fs.unlock();
        }
    }

    private static int countNonDeletes(Decision d) {
        int n = 0;
        for (Op op : d.ops) if (op.type != OpType.DELETE) n++;
        return n;
    }

    /** The game's folder on the device. */
    public static final class FolderFs implements Fs {
        private static final int MAX_DEPTH = 6;
        private final File root;

        public FolderFs(File root) {
            this.root = root;
        }

        @Override public Map<String, Long> list() {
            if (root == null || !root.isDirectory() || root.listFiles() == null) return null;
            Map<String, Long> out = new TreeMap<>();
            add(root, "", out, 0);
            return out;
        }

        private static void add(File folder, String prefix, Map<String, Long> out, int depth) {
            File[] files = folder.listFiles();
            if (files == null || depth > MAX_DEPTH) return;
            for (File f : files) {
                String name = f.getName();
                if (name.startsWith(".") || name.endsWith(".part")) continue;
                if (f.isDirectory()) add(f, prefix + name + "/", out, depth + 1);
                else if (f.isFile()) out.put(prefix + name, f.length());
            }
        }

        @Override public boolean exists(String name) {
            return new File(root, name).exists();
        }

        @Override public long size(String name) {
            File f = new File(root, name);
            return f.isFile() ? f.length() : -1;
        }

        @Override public boolean rename(String from, String to) {
            File target = new File(root, to);
            return !target.exists() && new File(root, from).renameTo(target);
        }

        @Override public boolean delete(String name) {
            return new File(root, name).delete();
        }

        @Override public boolean lock() {
            File lock = new File(root, LOCK);
            try {
                if (lock.createNewFile()) return true;
                if (System.currentTimeMillis() - lock.lastModified() > LOCK_STALE_MS && lock.delete()) return lock.createNewFile();
            } catch (IOException | SecurityException e) {
                return false;
            }
            return false;
        }

        @Override public void unlock() {
            new File(root, LOCK).delete();
        }
    }

    /** Checks a file of [root] against the pieces Steam's manifest gives for it: at most three (the first, one in the middle, the last), each read and summed. */
    public static final class FileContentCheck implements ContentCheck {
        private static final int MAX_PIECE = 16 * 1024 * 1024;
        private final File root;

        public FileContentCheck(File root) {
            this.root = root;
        }

        @Override public Boolean same(String name, PlanFile file) {
            if (file.chunks.isEmpty()) return null;
            List<Chunk> picked = new ArrayList<>(new LinkedHashSet<>(java.util.Arrays.asList(
                    file.chunks.get(0), file.chunks.get(file.chunks.size() / 2), file.chunks.get(file.chunks.size() - 1))));
            try (RandomAccessFile in = new RandomAccessFile(new File(root, name), "r")) {
                for (Chunk c : picked) {
                    if (c.length <= 0 || c.length > MAX_PIECE || c.offset + c.length > in.length()) return Boolean.FALSE;
                    byte[] bytes = new byte[c.length];
                    in.seek(c.offset);
                    in.readFully(bytes);
                    if (adler32Seed0(bytes, 0, bytes.length) != c.adler) return Boolean.FALSE;
                }
                return Boolean.TRUE;
            } catch (IOException | RuntimeException e) {
                return null;
            }
        }
    }

    /**
     * The checksum Steam's manifest gives each piece of a file: Adler-32 with both sums starting from 0 (JavaSteam's `Adler32.calculate(buffer)` is
     * `calculate(0, buffer)`, and `Util.validateSteam3FileChecksums` compares it with `ChunkData.checksum` over the uncompressed bytes at the piece's offset).
     */
    public static int adler32Seed0(byte[] bytes, int offset, int length) {
        long a = 0, b = 0;
        int i = offset, end = offset + length;
        while (i < end) {
            int n = Math.min(end - i, 5552);
            for (int k = 0; k < n; k++, i++) {
                a += bytes[i] & 0xff;
                b += a;
            }
            a %= 65521;
            b %= 65521;
        }
        return (int) ((b << 16) | a);
    }

    // ------------------------------------------------------------------------------------------------------------------------------------------------------------------
    // Confirmation signals
    // ------------------------------------------------------------------------------------------------------------------------------------------------------------------

    /**
     * What a line of the game's log says about its expansion files, or null: the engine mounted one ("Mounted main OBB: ..."), did not find one, or the downloader activity
     * started (the game did not find its files). Kept for reports; an observation, never a rule.
     */
    public static String signalOf(String line) {
        if (line == null) return null;
        int at = line.indexOf("Mounted ");
        if (at >= 0 && line.indexOf(" OBB", at) > at) return cut(line.substring(at));
        at = line.indexOf("OBB not found");
        if (at >= 0) return cut(line.substring(at));
        if (line.contains("DownloaderActivity") && (line.contains("START") || line.contains("Displayed") || line.contains("onCreate"))) {
            return "the expansion downloader started: " + cut(line.substring(Math.max(0, line.indexOf("DownloaderActivity") - 60)));
        }
        return null;
    }

    private static String cut(String text) {
        String t = text.trim();
        return t.length() > 240 ? t.substring(0, 240) : t;
    }
}
