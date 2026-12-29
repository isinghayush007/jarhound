package io.github.isinghayush007.jarhound.host;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.search.BooleanClause.Occur;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.BoostQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.Directory;
import org.apache.lucene.util.QueryBuilder;

/** In-memory Lucene index over a server tool's name, description and parameter names and descriptions. */
final class ToolIndex {

    static {
        // Lucene prints an optional Java vector API warning to stderr through java.util.logging;
        // the host does not pass the incubator module and does not need vectorization for 100 tools.
        Logger.getLogger("org.apache.lucene").setLevel(Level.OFF);
    }

    static final float NAME_BOOST = 5.0f;
    static final float PARAMETERS_BOOST = 2.0f;
    static final float DESCRIPTION_BOOST = 1.0f;

    private final Map<String, ServerConnections.ExposedTool> toolsById = new LinkedHashMap<>();
    private final Analyzer analyzer = new StandardAnalyzer();
    private final QueryBuilder queryBuilder = new QueryBuilder(analyzer);
    private final DirectoryReader reader;
    private final IndexSearcher searcher;

    ToolIndex(List<ServerConnections.ExposedTool> tools) {
        Directory directory = new ByteBuffersDirectory();
        try (IndexWriter writer = new IndexWriter(directory, new IndexWriterConfig(analyzer))) {
            for (ServerConnections.ExposedTool tool : tools) {
                toolsById.put(tool.qualifiedName(), tool);
                writer.addDocument(document(tool));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try {
            this.reader = DirectoryReader.open(directory);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        this.searcher = new IndexSearcher(reader);
    }

    /** Returns the tools that best match the query, best first, at most {@code limit}. */
    List<ServerConnections.ExposedTool> search(String queryText, int limit) {
        if (queryText == null || queryText.isBlank() || limit <= 0) {
            return List.of();
        }
        BooleanQuery.Builder combined = new BooleanQuery.Builder();
        addField(combined, "name", NAME_BOOST, queryText);
        addField(combined, "description", DESCRIPTION_BOOST, queryText);
        addField(combined, "parameters", PARAMETERS_BOOST, queryText);
        BooleanQuery query = combined.build();
        if (query.clauses().isEmpty()) {
            return List.of();
        }
        try {
            TopDocs hits = searcher.search(query, limit);
            List<ServerConnections.ExposedTool> results = new ArrayList<>();
            for (ScoreDoc hit : hits.scoreDocs) {
                String id = searcher.storedFields().document(hit.doc).get("id");
                ServerConnections.ExposedTool tool = toolsById.get(id);
                if (tool != null) {
                    results.add(tool);
                }
            }
            return results;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void addField(BooleanQuery.Builder combined, String field, float boost, String queryText) {
        Query fieldQuery = queryBuilder.createBooleanQuery(field, queryText);
        if (fieldQuery != null) {
            combined.add(new BoostQuery(fieldQuery, boost), Occur.SHOULD);
        }
    }

    private static Document document(ServerConnections.ExposedTool tool) {
        Document document = new Document();
        document.add(new StringField("id", tool.qualifiedName(), Field.Store.YES));
        document.add(new TextField("name", nameText(tool.definition().name()), Field.Store.NO));
        String description = tool.definition().description() == null ? "" : tool.definition().description();
        document.add(new TextField("description", description, Field.Store.NO));
        document.add(new TextField("parameters", parametersText(tool.definition().inputSchema()), Field.Store.NO));
        return document;
    }

    static String nameText(String name) {
        if (name == null) {
            return "";
        }
        String spaced = name.replace('_', ' ')
                .replaceAll("([a-z0-9])([A-Z])", "$1 $2")
                .replaceAll("([A-Z]+)([A-Z][a-z])", "$1 $2");
        return spaced + " " + name;
    }

    static String parametersText(Map<String, Object> schema) {
        if (schema == null || !(schema.get("properties") instanceof Map<?, ?> properties)) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        properties.forEach((key, value) -> {
            text.append(nameText(String.valueOf(key))).append(' ');
            if (value instanceof Map<?, ?> property && property.get("description") instanceof String description) {
                text.append(description).append(' ');
            }
        });
        return text.toString();
    }
}
