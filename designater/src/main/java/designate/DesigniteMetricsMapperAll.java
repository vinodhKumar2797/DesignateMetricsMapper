package designate;

import com.opencsv.CSVReader;
import com.opencsv.CSVWriter;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.revwalk.*;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.TreeWalk;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public class DesigniteMetricsMapperAll {

    private static final long DESIGNITE_TIMEOUT_SEC = 900;

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Usage: java -jar designite-mapper-jar-with-dependencies.jar <repoPath> <DesigniteJava.jar> <outputCsv> [--include-merges=false]");
            System.exit(1);
        }
        Path repoPath    = Paths.get(args[0]).toAbsolutePath();
        Path designiteJar= Paths.get(args[1]).toAbsolutePath();
        Path outputCsv   = Paths.get(args[2]).toAbsolutePath();
        boolean includeMerges = false;
        for (int i=3;i<args.length;i++) {
            if (args[i].startsWith("--include-merges=")) includeMerges = Boolean.parseBoolean(args[i].substring("--include-merges=".length()));
        }

        try (Repository repo = new FileRepositoryBuilder().findGitDir(repoPath.toFile()).build()) {
            System.out.println("Repo: " + repo.getDirectory());

            // Collect ALL edges parent->child from oldest -> newest
            List<Edge> edges = collectAllEdges(repo, includeMerges);
            System.out.println("Edges to process (oldest->newest): " + edges.size());
            if (edges.isEmpty()) {
                System.err.println("No edges found. If the repo is shallow, run: git -C " + repoPath + " fetch --unshallow");
                return;
            }

            boolean wroteHeader = false;

            for (int idx = 0; idx < edges.size(); idx++) {
                Edge e = edges.get(idx);
                RevCommit parent = e.parent;
                RevCommit child  = e.child;

                // Export PARENT snapshot & gather file list to help map (pkg,type)->path
                Path tmpSrc = Files.createTempDirectory("tree-" + parent.getName().substring(0, 7));
                Path dOut   = Files.createTempDirectory("designite-" + parent.getName().substring(0, 7));
                try {
                    Set<String> parentFiles = exportTreeAndList(repo, parent, tmpSrc);

                    // Run DesigniteJava on parent tree
                    runDesignite(designiteJar, tmpSrc, dOut);

                    // Parse class-level outputs
                    DesigniteBundle leftD = parseDesigniteOutputs(dOut);

                    // TypeMetrics master
                    Map<Key, Map<String, String>> tm = leftD.typeMetrics;

                    // Smells
                    Map<Key, Set<String>> designSmells = leftD.designSmells;
                    Map<Key, Set<String>> testSmells   = leftD.testabilitySmells;

                    try (CSVWriter w = openCsv(outputCsv, wroteHeader)) {
                        if (!wroteHeader) {
                            w.writeNext(csvHeader());
                            wroteHeader = true;
                        }

                        for (Key k : tm.keySet()) {
                            // Map (pkg,type) to a file path inside parent snapshot
                            String fileAtParent = findBestPathForType(k.pkg, k.type, parentFiles);

                            Map<String,String> m = tm.getOrDefault(k, Map.of());

                            // Design smells (flags + count)
                            Set<String> dset = safeSmellSet(designSmells.get(k));
                            boolean hasGod = hasSmell(dset, "God Class");
                            boolean hasBrain = containsToken(dset, "brain");
                            boolean hasShotgun = hasSmell(dset, "Shotgun Surgery");
                            boolean hasDataClass = hasSmell(dset, "Data Class");
                            boolean hasRefusedBequest = hasSmell(dset, "Refused Bequest");
                            boolean hasLeaky = containsToken(dset, "leaky");
                            int dcount = dset.size();

                            // Testability smells (flags + count)
                            Set<String> tset = safeSmellSet(testSmells.get(k));
                            boolean hasGeneralFixture = hasSmell(tset, "General Fixture");
                            boolean hasIndirectTesting = hasSmell(tset, "Indirect Testing");
                            boolean hasEagerTest = hasSmell(tset, "Eager Test");
                            boolean hasLazyTest  = hasSmell(tset, "Lazy Test");
                            int tcount = tset.size();

                            w.writeNext(new String[] {
                                    String.valueOf(idx+1),              // commit_index
                                    parent.getName(),                    // left_commit_id (parent)
                                    child.getName(),                     // child_commit_id (trace)
                                    projectNameFromRepo(repoPath),       // project_name
                                    k.pkg,                               // package_name
                                    k.type,                              // type_name
                                    nz(fileAtParent),                    // file_path at parent snapshot
                                    nz(m.get("LOC")), nz(m.get("SLOC")), nz(m.get("WMC")), nz(m.get("RFC")),
                                    nz(m.get("CBO")), nz(m.get("LCOM")), nz(m.get("TCC")), nz(m.get("NOM")),
                                    nz(m.get("NOA")), nz(m.get("DIT")), nz(m.get("NOC")),
                                    nz(coalesce(m.get("fanIn"),  m.get("FANIN"))),
                                    nz(coalesce(m.get("fanOut"), m.get("FANOUT"))),

                                    String.valueOf(dcount),
                                    b(hasGod), b(hasBrain), b(hasShotgun), b(hasDataClass), b(hasRefusedBequest), b(hasLeaky),

                                    String.valueOf(tcount),
                                    b(hasGeneralFixture), b(hasIndirectTesting), b(hasEagerTest), b(hasLazyTest)
                            });
                        }
                    }
                } finally {
                    deleteRecursive(tmpSrc);
                    deleteRecursive(dOut);
                }
            }
        }
    }

    // ---------- data & collection ----------

    static class Edge { final RevCommit parent, child; Edge(RevCommit p, RevCommit c){ parent=p; child=c; } }
    static record Key(String pkg, String type) {}
    static class DesigniteBundle {
        Map<Key, Map<String,String>> typeMetrics = new HashMap<>();
        Map<Key, Set<String>> designSmells = new HashMap<>();
        Map<Key, Set<String>> testabilitySmells = new HashMap<>();
    }

    /** Oldest→Newest edges across full history; first parent only unless includeMerges=true */
    private static List<Edge> collectAllEdges(Repository repo, boolean includeMerges) throws IOException {
        List<Edge> out = new ArrayList<>();
        List<RevCommit> commits = collectOrdered(repo, null, "HEAD"); // full reachable history
        for (RevCommit c : commits) {
            int pc = c.getParentCount();
            if (pc == 0) continue;
            int toProcess = includeMerges ? pc : 1;
            for (int i=0;i<toProcess;i++) out.add(new Edge(c.getParent(i), c));
        }
        return out;
    }

    private static List<RevCommit> collectOrdered(Repository repo, String startSha, String endSha) throws IOException {
        ObjectId endId = repo.resolve((endSha == null ? "HEAD" : endSha) + "^{commit}");
        if (endId == null) throw new IllegalArgumentException("Cannot resolve end: " + endSha);
        List<RevCommit> collected = new ArrayList<>();
        try (RevWalk walk = new RevWalk(repo)) {
            RevCommit end = walk.parseCommit(endId);
            walk.markStart(end);
            RevCommit c;
            while ((c = walk.next()) != null) collected.add(c);
        }
        Collections.reverse(collected); // oldest->newest
        return collected;
    }

    // ---------- export + run designite ----------

    private static Set<String> exportTreeAndList(Repository repo, RevCommit commit, Path outDir) throws IOException {
        Set<String> files = new HashSet<>();
        try (TreeWalk tw = new TreeWalk(repo)) {
            tw.addTree(commit.getTree());
            tw.setRecursive(true);
            while (tw.next()) {
                String path = tw.getPathString();
                files.add(norm(path));
                Path dst = outDir.resolve(path);
                Files.createDirectories(dst.getParent());
                ObjectLoader loader = repo.open(tw.getObjectId(0));
                Files.write(dst, loader.getBytes());
            }
        }
        return files;
    }

    private static void runDesignite(Path designiteJar, Path srcFolder, Path outDir)
            throws IOException, InterruptedException {
        Process p = new ProcessBuilder("java", "-jar", designiteJar.toString(),
                "-i", srcFolder.toString(), "-o", outDir.toString())
                .redirectErrorStream(true).start();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            while (br.readLine() != null) {}
        }
        if (!p.waitFor(DESIGNITE_TIMEOUT_SEC, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new RuntimeException("DesigniteJava timed out");
        }
        if (p.exitValue() != 0) throw new RuntimeException("DesigniteJava failed (exit " + p.exitValue() + ")");
    }

    private static DesigniteBundle parseDesigniteOutputs(Path out) throws IOException {
        DesigniteBundle b = new DesigniteBundle();

        Path tm = out.resolve("TypeMetrics.csv");
        if (Files.exists(tm)) {
            try (CSVReader r = new CSVReader(Files.newBufferedReader(tm, StandardCharsets.UTF_8))) {
                String[] H = r.readNext(); if (H == null) H = new String[0];
                Map<String,Integer> idx = headerIndex(H);
                String[] row;
                while ((row = r.readNext()) != null) {
                    String pkg = get(row, idx, "Package Name");
                    String type = get(row, idx, "Type Name");
                    if (type == null || type.isBlank()) continue;
                    Key k = new Key(nz(pkg), type);
                    Map<String,String> metrics = new HashMap<>();
                    metrics.put("LOC",  get(row, idx, "LOC"));
                    metrics.put("SLOC", get(row, idx, "SLOC"));
                    metrics.put("WMC",  get(row, idx, "WMC"));
                    metrics.put("RFC",  get(row, idx, "RFC"));
                    metrics.put("CBO",  get(row, idx, "CBO"));
                    metrics.put("LCOM", get(row, idx, "LCOM"));
                    metrics.put("TCC",  get(row, idx, "TCC"));
                    metrics.put("NOM",  get(row, idx, "NOM"));
                    metrics.put("NOA",  get(row, idx, "NOA"));
                    metrics.put("DIT",  get(row, idx, "DIT"));
                    metrics.put("NOC",  get(row, idx, "NOC"));
                    metrics.put("fanIn",  coalesce(get(row, idx, "fanIn"),  get(row, idx, "FANIN")));
                    metrics.put("fanOut", coalesce(get(row, idx, "fanOut"), get(row, idx, "FANOUT")));
                    b.typeMetrics.put(k, metrics);
                }
            } catch (Exception e) { throw new IOException("Failed parsing TypeMetrics.csv", e); }
        }

        Path ds = out.resolve("DesignSmells.csv");
        if (Files.exists(ds)) {
            try (CSVReader r = new CSVReader(Files.newBufferedReader(ds, StandardCharsets.UTF_8))) {
                String[] H = r.readNext(); if (H == null) H = new String[0];
                Map<String,Integer> idx = headerIndex(H);
                String[] row;
                while ((row = r.readNext()) != null) {
                    String scope = get(row, idx, "Scope");
                    if (scope != null && !"Type".equalsIgnoreCase(scope)) continue;
                    String pkg  = get(row, idx, "Package Name");
                    String type = get(row, idx, "Type Name");
                    String smell = get(row, idx, "Smell Name");
                    if (type == null || smell == null || smell.isBlank()) continue;
                    Key k = new Key(nz(pkg), type);
                    b.designSmells.computeIfAbsent(k, x -> new HashSet<>()).add(smell.trim());
                }
            } catch (Exception e) { throw new IOException("Failed parsing DesignSmells.csv", e); }
        }

        Path ts = out.resolve("TestabilitySmells.csv");
        if (Files.exists(ts)) {
            try (CSVReader r = new CSVReader(Files.newBufferedReader(ts, StandardCharsets.UTF_8))) {
                String[] H = r.readNext(); if (H == null) H = new String[0];
                Map<String,Integer> idx = headerIndex(H);
                String[] row;
                while ((row = r.readNext()) != null) {
                    String scope = get(row, idx, "Scope");
                    if (scope != null && !"Type".equalsIgnoreCase(scope)) continue;
                    String pkg  = get(row, idx, "Package Name");
                    String type = get(row, idx, "Type Name");
                    String smell = get(row, idx, "Smell Name");
                    if (type == null || smell == null || smell.isBlank()) continue;
                    Key k = new Key(nz(pkg), type);
                    b.testabilitySmells.computeIfAbsent(k, x -> new HashSet<>()).add(smell.trim());
                }
            } catch (Exception e) { throw new IOException("Failed parsing TestabilitySmells.csv", e); }
        }

        return b;
    }

    // ---------- mapping (pkg,type) → file path ----------

    private static String findBestPathForType(String pkg, String type, Collection<String> candidatePaths) {
        List<String> cands = candidatePaths.stream().filter(Objects::nonNull).map(DesigniteMetricsMapperAll::norm).toList();

        for (String f : cands) if (isExactTypeFile(f, type) && hasPackageFragment(f, pkg)) return f; // strict
        for (String f : cands) if (isExactTypeFile(f, type)) return f;                                // filename only

        String suffix = (pkg == null || pkg.isBlank()) ? ("/" + type + ".java") : ("/" + pkg.replace('.', '/') + "/" + type + ".java");
        for (String f : cands) if (f.endsWith(suffix)) return f;
        return suffix.startsWith("/") ? suffix.substring(1) : suffix; // visible fallback
    }

    private static boolean isExactTypeFile(String path, String type) {
        String n = norm(path);
        return n.endsWith("/" + type + ".java");
    }
    private static boolean hasPackageFragment(String path, String pkg) {
        if (pkg == null || pkg.isBlank()) return true;
        String n = norm(path);
        String frag = "/" + pkg.replace('.', '/') + "/";
        return n.contains(frag);
    }

    // ---------- CSV + misc helpers ----------

    private static CSVWriter openCsv(Path out, boolean append) throws IOException {
        Files.createDirectories(out.getParent());
        if (append && Files.exists(out)) {
            return new CSVWriter(Files.newBufferedWriter(out, StandardCharsets.UTF_8, StandardOpenOption.APPEND));
        } else {
            return new CSVWriter(Files.newBufferedWriter(out, StandardCharsets.UTF_8));
        }
    }

    private static String[] csvHeader() {
        return new String[] {
            "commit_index","left_commit_id","child_commit_id","project_name","package_name","type_name","file_path",
            "LOC","SLOC","WMC","RFC","CBO","LCOM","TCC","NOM","NOA","DIT","NOC","fanIn","fanOut",
            "design_smell_count","has_GodClass","has_BrainClass","has_ShotgunSurgery","has_DataClass","has_RefusedBequest","has_LeakyEncapsulation",
            "testability_smell_count","has_GeneralFixture","has_IndirectTesting","has_EagerTest","has_LazyTest"
        };
    }

    private static Map<String,Integer> headerIndex(String[] H) {
        Map<String,Integer> m = new HashMap<>();
        for (int i=0;i<(H==null?0:H.length);i++) m.put(H[i], i);
        return m;
    }
    private static String get(String[] row, Map<String,Integer> idx, String col) {
        Integer i = idx.get(col);
        return (i == null || i >= row.length) ? null : row[i];
    }
    private static String coalesce(String... vals){ for (String v: vals) if (v != null && !v.isBlank()) return v; return null; }
    private static Set<String> safeSmellSet(Set<String> s){
        if (s == null) return Collections.emptySet();
        return s.stream().filter(Objects::nonNull).map(String::trim).filter(x->!x.isEmpty()).collect(Collectors.toSet());
    }
    private static boolean hasSmell(Set<String> set, String exact){ for (String s: set) if (s.equalsIgnoreCase(exact)) return true; return false; }
    private static boolean containsToken(Set<String> set, String tokenLower){
        String t = tokenLower.toLowerCase(Locale.ROOT);
        for (String s: set) if (s.toLowerCase(Locale.ROOT).contains(t)) return true;
        return false;
    }
    private static String nz(String s){ return s==null? "": s; }
    private static String b(boolean v){ return v? "true":"false"; }
    private static String norm(String p){
        if (p == null) return "";
        String s = p.replace('\\','/');
        while (s.contains("//")) s = s.replace("//","/");
        return s;
    }
    private static String projectNameFromRepo(Path repoPath) {
        Path p = repoPath.getFileName();
        return p == null ? "" : p.toString();
    }
    private static void deleteRecursive(Path p) {
        if (p == null) return;
        try {
            if (!Files.exists(p)) return;
            Files.walk(p).sorted(Comparator.reverseOrder()).forEach(q -> {
                try { Files.deleteIfExists(q); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }
}
