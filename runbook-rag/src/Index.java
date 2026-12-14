import java.util.*;
import java.util.regex.Pattern;

/** 小型语料的只读索引。更新完毕后整体替换，查询使用同一快照。 */
final class Index {
    record Passage(String file, String heading, int line, String text, Map<String,Integer> terms) {}
    record Hit(Passage passage, double bm25, double cosine, double rank) {}
    private static final Pattern WORD = Pattern.compile("[a-z0-9]+|[\\p{IsHan}]+");
    private final List<Passage> chunks = new ArrayList<>();
    private final Map<String,Integer> df = new HashMap<>();
    private final List<Integer> lengths = new ArrayList<>();
    private final List<double[]> vectors;
    private final double average;

    Index(Map<String,String> docs, Models models) throws Exception {
        docs.forEach(this::split);
        for (var p : chunks) {
            p.terms.keySet().forEach(t -> df.merge(t, 1, Integer::sum));
            lengths.add(p.terms.values().stream().mapToInt(Integer::intValue).sum());
        }
        average = lengths.stream().mapToInt(i -> i).average().orElse(1);
        vectors = models.embed(chunks.stream().map(p -> p.heading + "\n" + p.text).toList());
    }

    private static Map<String,Integer> tokens(String text) {
        var terms = new HashMap<String,Integer>();
        var matcher = WORD.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String word = matcher.group();
            if (word.charAt(0) < 128) {
                if (!Set.of("is","the","a","to","of","in").contains(word))
                    terms.merge(word, 1, Integer::sum);
            } else {
                for (int i = 1; i < word.length(); i++)
                    terms.merge(word.substring(i-1,i+1), 1, Integer::sum);
            }
        }
        return terms;
    }

    private void split(String file, String doc) {
        String title = file;
        StringBuilder part = new StringBuilder();
        int start = 1, line = 0;
        for (String row : doc.split("\\R")) {
            line++;
            boolean heading = row.matches("^#{1,6}\\s+.*");
            if (heading || row.isBlank() || part.length() + row.length() > 700) {
                add(file, title, start, part.toString());
                part.setLength(0);
            }
            if (heading) title = row.replaceFirst("^#+\\s+", "");
            else if (!row.isBlank()) {
                if (part.isEmpty()) start = line;
                part.append(row).append('\n');
            }
        }
        add(file, title, start, part.toString());
    }

    private void add(String file, String title, int line, String raw) {
        String body = raw.strip();
        for (int i = 0; i < body.length(); i += 620) {
            String text = body.substring(i, Math.min(i + 700, body.length()));
            chunks.add(new Passage(file, title, line, text, tokens(file+" "+title+" "+title+" "+text)));
            if (i + 700 >= body.length()) break;
        }
    }

    /** 对两路候选分别排序，使用倒数排名融合，避免混用打分尺度。 */
    List<Hit> search(String question, Models models) throws Exception {
        if (chunks.isEmpty()) return List.of();
        var query = tokens(question).keySet();
        var codes = query.stream().filter(t -> t.matches("[45][0-9]{2}")).toList();
        var vector = vectors.isEmpty() ? null : models.embed(List.of(question)).getFirst();
        double[] lexical = new double[chunks.size()], dense = new double[chunks.size()];
        double[] rank = new double[chunks.size()];
        for (int i = 0; i < chunks.size(); i++) {
            var terms = chunks.get(i).terms;
            if (!codes.isEmpty() && codes.stream().noneMatch(terms::containsKey)) continue;
            int matches = 0;
            for (var t : query) {
                int tf = terms.getOrDefault(t, 0);
                if (tf == 0) continue;
                matches++;
                double idf = Math.log((chunks.size()+1.0)/(df.get(t)+0.5));
                lexical[i] += idf * tf * 2.2 / (tf + 1.2*(0.25 + 0.75*lengths.get(i)/average));
            }
            if (matches < 2 && query.size() > 2 &&
                query.stream().noneMatch(t -> t.matches("[a-z0-9]{2,}") && terms.containsKey(t)))
                lexical[i] = 0;
            if (vector != null) {
                var v = vectors.get(i);
                if (v.length != vector.length) throw new IllegalStateException("Embedding size changed");
                for (int j = 0; j < v.length; j++) dense[i] += vector[j]*v[j];
            }
        }
        fuse(lexical, rank, 0);
        if (vector != null) fuse(dense, rank, models.threshold());
        var hits = new ArrayList<Hit>();
        for (int i = 0; i < chunks.size(); i++)
            if (rank[i] > 0) hits.add(new Hit(chunks.get(i),lexical[i],dense[i],rank[i]));
        return hits.stream().sorted(Comparator.comparingDouble(Hit::rank).reversed()).limit(3).toList();
    }

    private static void fuse(double[] scores, double[] rank, double floor) {
        var ids = new ArrayList<Integer>();
        for (int i = 0; i < scores.length; i++) if (scores[i] > floor) ids.add(i);
        ids.sort(Comparator.comparingDouble(i -> -scores[i]));
        for (int i = 0; i < Math.min(10,ids.size()); i++) rank[ids.get(i)] += 1.0/(61+i);
    }
}
