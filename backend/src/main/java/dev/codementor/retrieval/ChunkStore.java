package dev.codementor.retrieval;

import dev.codementor.config.AppProperties;
import dev.codementor.embedding.VectorMath;
import dev.codementor.ingestion.chunk.Chunk;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

// Data access for the chunk table: writes from ingestion, and the two first-stage retrievers:
//   * vectorSearch  -> pgvector HNSW approximate nearest neighbours by cosine distance (<=>)
//   * keywordSearch -> Postgres full-text search ranked by ts_rank_cd (BM25-like)
// Both always filter by repo and optionally by language / path prefix.
@Repository
public class ChunkStore {

    private static final Set<String> ITERATIVE_SCAN_MODES = Set.of("off", "strict_order", "relaxed_order");

    private static final String COLUMNS =
            "id, repo_id, path, language, kind, symbol, start_line, end_line, header, content";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final int efSearch;
    private final String iterativeScan;

    // efSearch and iterativeScan come from config and are validated, because SET LOCAL cannot take bind parameters.
    public ChunkStore(JdbcTemplate jdbc, TransactionTemplate tx, AppProperties props) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.efSearch = Math.max(1, Math.min(1000, props.retrieval().hnswEfSearch()));
        String mode = props.retrieval().hnswIterativeScan();
        this.iterativeScan = mode == null || mode.isBlank() ? null : mode.strip().toLowerCase();
        if (this.iterativeScan != null && !ITERATIVE_SCAN_MODES.contains(this.iterativeScan)) {
            throw new IllegalArgumentException("app.retrieval.hnsw-iterative-scan must be one of " + ITERATIVE_SCAN_MODES);
        }
    }

    // Inserts the chunks of one file together with their embeddings (same order) in one JDBC batch.
    public void insert(long repoId, long fileId, List<Chunk> chunks, List<float[]> embeddings) {
        if (chunks.size() != embeddings.size()) {
            throw new IllegalArgumentException("chunks and embeddings differ in size");
        }
        List<Object[]> rows = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            Chunk c = chunks.get(i);
            rows.add(new Object[] {
                    repoId, fileId, c.path(), c.language(), c.kind().name(), c.symbol(), c.startLine(), c.endLine(),
                    c.header(), c.content(), IdentifierTokenizer.expandForIndex(c.header() + "\n" + c.content()),
                    VectorMath.toPgVector(embeddings.get(i))});
        }
        jdbc.batchUpdate("""
                INSERT INTO chunk (repo_id, file_id, path, language, kind, symbol, start_line, end_line,
                                   header, content, search_text, embedding)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS vector))
                """, rows);
    }

    // Removes every chunk of a file (before re-inserting the new version).
    public void deleteByFile(long fileId) {
        jdbc.update("DELETE FROM chunk WHERE file_id = ?", fileId);
    }

    // Number of chunks in a repository.
    public int countByRepo(long repoId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM chunk WHERE repo_id = ?", Integer.class, repoId);
        return n == null ? 0 : n;
    }

    // Approximate k-NN by cosine distance using the HNSW index. Score returned = cosine similarity (1 - distance).
    // hnsw.ef_search (candidate list size during graph search) trades latency for recall; iterative_scan lets
    // pgvector >= 0.8 keep searching when the WHERE filters remove too many neighbours (avoids under-filled results).
    public List<RetrievedChunk> vectorSearch(long repoId, float[] query, SearchFilters filters, int k) {
        String vector = VectorMath.toPgVector(query);
        StringBuilder sql = new StringBuilder("SELECT ").append(COLUMNS)
                .append(", 1 - (embedding <=> CAST(? AS vector)) AS score FROM chunk WHERE repo_id = ?");
        List<Object> args = new ArrayList<>(List.of(vector, repoId));
        appendFilters(sql, args, filters);
        sql.append(" ORDER BY embedding <=> CAST(? AS vector) LIMIT ?");
        args.add(vector);
        args.add(k);
        return tx.execute(status -> {
            jdbc.execute("SET LOCAL hnsw.ef_search = " + efSearch);
            if (iterativeScan != null) {
                jdbc.execute("SET LOCAL hnsw.iterative_scan = " + iterativeScan);
            }
            return jdbc.query(sql.toString(), MAPPER, args.toArray());
        });
    }

    // Keyword search scored with BM25 (binary term frequency) on top of Postgres full-text search.
    //
    //   score(d) = sum over matched terms t of  idf(t) * (k1 + 1) / (1 + k1 * (1 - b + b * |d| / avgdl))
    //   idf(t)   = ln(1 + (N - df(t) + 0.5) / (df(t) + 0.5))
    //
    // Why: ts_rank_cd alone has no IDF, so a term found in every chunk ("gson", "json") weighs as much as a rare,
    // decisive one ("NumberLimits"). df(t) is a cheap COUNT through the GIN index, cached per repository index
    // state. Term frequency is clipped to 1 because chunks are short (method-sized); a tiny ts_rank_cd term
    // breaks ties in favour of chunks where the query terms appear close together.
    public List<RetrievedChunk> keywordSearch(long repoId, List<String> terms, SearchFilters filters, int k) {
        if (terms == null || terms.isEmpty()) {
            return List.of();
        }
        CorpusStats stats = corpusStats(repoId);
        if (stats.chunks() == 0) {
            return List.of();
        }
        List<String> kept = new ArrayList<>();
        List<Double> idfs = new ArrayList<>();
        for (String term : terms) {
            int df = stats.df().computeIfAbsent(term, t -> documentFrequency(repoId, t));
            if (df > 0) {
                kept.add(term);
                idfs.add(Math.log(1 + (stats.chunks() - df + 0.5) / (df + 0.5)));
            }
        }
        if (kept.isEmpty()) {
            return List.of();
        }
        StringBuilder idfSum = new StringBuilder("0");
        List<Object> args = new ArrayList<>();
        for (int i = 0; i < kept.size(); i++) {
            idfSum.append(" + CASE WHEN tsv @@ to_tsquery('english', ?) THEN ? ELSE 0 END");
            args.add(kept.get(i));
            args.add(idfs.get(i));
        }
        StringBuilder sql = new StringBuilder("SELECT ").append(COLUMNS).append(", (").append(idfSum)
                .append(") * ").append(BM25_K1 + 1).append(" / (1 + ").append(BM25_K1)
                .append(" * (1 - ").append(BM25_B).append(" + ").append(BM25_B)
                .append(" * length(tsv) / ?)) + 0.01 * ts_rank_cd(tsv, q, 1) AS score")
                .append(" FROM chunk, to_tsquery('english', ?) q WHERE repo_id = ? AND tsv @@ q");
        args.add(Math.max(1.0, stats.avgLength()));
        args.add(String.join(" | ", kept));
        args.add(repoId);
        appendFilters(sql, args, filters);
        sql.append(" ORDER BY score DESC, id LIMIT ?");
        args.add(k);
        return jdbc.query(sql.toString(), MAPPER, args.toArray());
    }

    // Number of chunks of a repository that contain a term (served by the GIN index).
    private int documentFrequency(long repoId, String term) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM chunk WHERE repo_id = ? AND tsv @@ to_tsquery('english', ?)",
                Integer.class, repoId, term);
        return n == null ? 0 : n;
    }

    // Corpus statistics (N, average document length, df cache). Recomputed whenever the repository's chunk set
    // changes; the fingerprint (count + max id) changes on every re-index.
    private CorpusStats corpusStats(long repoId) {
        return jdbc.query("SELECT count(*) AS n, coalesce(max(id), 0) AS m, coalesce(avg(length(tsv)), 0) AS avgdl FROM chunk WHERE repo_id = ?",
                rs -> {
                    rs.next();
                    String fingerprint = rs.getLong("n") + ":" + rs.getLong("m");
                    CorpusStats cached = statsCache.get(repoId);
                    if (cached != null && cached.fingerprint().equals(fingerprint)) {
                        return cached;
                    }
                    CorpusStats fresh = new CorpusStats(fingerprint, rs.getInt("n"), rs.getDouble("avgdl"), new ConcurrentHashMap<>());
                    statsCache.put(repoId, fresh);
                    return fresh;
                }, repoId);
    }

    // Adds optional language / path-prefix predicates with bind parameters.
    private static void appendFilters(StringBuilder sql, List<Object> args, SearchFilters filters) {
        if (filters == null) {
            return;
        }
        if (filters.language() != null) {
            sql.append(" AND language = ?");
            args.add(filters.language());
        }
        if (filters.likePattern() != null) {
            sql.append(" AND path LIKE ? ESCAPE '\\'");
            args.add(filters.likePattern());
        }
    }

    private static final RowMapper<RetrievedChunk> MAPPER = ChunkStore::map;

    // BM25 parameters: k1 = term-frequency saturation, b = strength of document-length normalisation.
    static final double BM25_K1 = 1.2;
    static final double BM25_B = 0.75;

    // Per-repository statistics used for IDF and length normalisation.
    private record CorpusStats(String fingerprint, int chunks, double avgLength, Map<String, Integer> df) {
    }

    private final Map<Long, CorpusStats> statsCache = new ConcurrentHashMap<>();

    // Maps one result row to a RetrievedChunk.
    private static RetrievedChunk map(ResultSet rs, int row) throws SQLException {
        return new RetrievedChunk(
                rs.getLong("id"), rs.getLong("repo_id"), rs.getString("path"), rs.getString("language"),
                rs.getString("kind"), rs.getString("symbol"), rs.getInt("start_line"), rs.getInt("end_line"),
                rs.getString("header"), rs.getString("content"), rs.getDouble("score"));
    }
}
