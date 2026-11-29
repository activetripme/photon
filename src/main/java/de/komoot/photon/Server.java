package de.komoot.photon;

import de.komoot.photon.analyzer.config.AnalyzerConfig;
import de.komoot.photon.config.PhotonDBConfig;
import de.komoot.photon.nominatim.model.NameNormalizer;
import de.komoot.photon.opensearch.*;
import de.komoot.photon.query.ReverseRequest;
import de.komoot.photon.query.SimpleSearchRequest;
import de.komoot.photon.query.StructuredSearchRequest;
import de.komoot.photon.searcher.SearchHandler;
import org.apache.hc.core5.http.HttpHost;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codelibs.opensearch.runner.OpenSearchRunner;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.opensearch.client.json.JsonData;
import org.opensearch.client.json.jackson3.JacksonJsonpMapper;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.HealthStatus;
import org.opensearch.client.opensearch._types.OpenSearchException;
import org.opensearch.client.opensearch.tasks.GroupBy;
import org.opensearch.client.transport.OpenSearchTransport;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5TransportBuilder;
import org.opensearch.common.Priority;
import org.opensearch.transport.client.Requests;
import org.opensearch.action.admin.cluster.health.ClusterHealthResponse;
import org.opensearch.client.util.MissingRequiredPropertyException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeUnit;

@NullMarked
public class Server {
    /**
     * Database version created by new imports with the current code.
     * <p>
     * Format must be: major.minor.patch-dev
     * <p>
     * Increase to next to be released version when the database layout
     * changes in an incompatible way. If it is already at the next released
     * version, increase the dev version.
     */
    public static final String DATABASE_VERSION = "1.0.0-4";

    /**
     * Системное свойство: сколько секунд при старте ждать жёлтый статус индекса
     * (по умолчанию {@value #DEFAULT_CLUSTER_HEALTH_TIMEOUT_SEC}).
     * <p>
     * Стоковый {@code OpenSearchRunner.ensureYellow} ждёт 30 с и бросает исключение.
     * При занятом диске (например, на том же сервере принимают большой файл) индекс
     * восстанавливается дольше: Photon завершается, systemd перезапускает его, и так
     * по кругу, пока диск не освободится (28.11.2026 — поиск не работал почти 4 часа).
     */
    public static final String CLUSTER_HEALTH_TIMEOUT_PROPERTY = "photon.clusterHealthTimeoutSec";
    private static final int DEFAULT_CLUSTER_HEALTH_TIMEOUT_SEC = 300;
    /* Один запрос статуса длится столько секунд, пока индекс не готов. */
    private static final int CLUSTER_HEALTH_POLL_SEC = 5;

    private static final Logger LOGGER = LogManager.getLogger();

    final PhotonDocSerializer photonDocSerializer = new PhotonDocSerializer();

    private final OpenSearchTransport transport;
    @Nullable private OpenSearchRunner runner = null;

    public Server(PhotonDBConfig config, boolean create) throws IOException {
        final File dataDirectory = new File(config.getDataDirectory(), "photon_data");
        if (!create && config.getTransportAddresses().isEmpty()) {
            if (!dataDirectory.isDirectory()) {
                LOGGER.error("Data directory '{}' doesn't exist.", dataDirectory.getAbsolutePath());
                throw new IOException("OpenSearch database not found.");
            }

            final File nodeDirectory = new File(dataDirectory, "node_1");

            if (!nodeDirectory.isDirectory()) {
                LOGGER.error("Data directory '{}' seems to be empty. Are you using an index for OpenSearch?",
                        dataDirectory.getAbsolutePath());
                throw new IOException("OpenSearch database not found.");
            }
        }

        HttpHost[] hosts;
        if (config.getTransportAddresses().isEmpty()) {
            hosts = startInternal(dataDirectory, config.getCluster());
        } else {
            hosts = config.getTransportAddresses().stream()
                    .map(addr -> addr.split(":", 2))
                    .map(parts -> new HttpHost("http", parts[0],
                        parts.length > 1 ? Integer.parseInt(parts[1]) : 9201))
                    .toArray(HttpHost[]::new);
        }

        final var mapper = JsonMapper.builder()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                .configure(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, false)
                .addModule(new SimpleModule().addSerializer(photonDocSerializer))
                .build();

        transport = ApacheHttpClient5TransportBuilder
                .builder(hosts)
                .setMapper(new JacksonJsonpMapper(mapper))
                .build();

        waitForReady();
    }

    private HttpHost[] startInternal(File dataDirectory, String clusterName) {
        runner = new OpenSearchRunner();
        runner.onBuild((number, settingsBuilder) -> {
            settingsBuilder.put("http.cors.enabled", false);
            settingsBuilder.put("discovery.type", "single-node");
            settingsBuilder.putList("discovery.seed_hosts", "127.0.0.1:9201");
            settingsBuilder.put("indices.query.bool.max_clause_count", "30000");
            settingsBuilder.put("index.codec", "best_compression");
        }).build(OpenSearchRunner.newConfigs()
                .basePath(dataDirectory.getAbsolutePath())
                .clusterName(clusterName)
                .numOfNode(1)
        );

        waitForYellow(runner);

        HttpHost[] hosts = new HttpHost[runner.getNodeSize()];

        for (int i = 0; i < runner.getNodeSize(); ++i) {
            hosts[i] = new HttpHost("http", "127.0.0.1", Integer.parseInt(runner.getNode(i).settings().get("http.port")));
        }

        return hosts;
    }

    /**
     * Ждёт жёлтый статус индекса до {@value #DEFAULT_CLUSTER_HEALTH_TIMEOUT_SEC} секунд
     * (настраивается свойством {@link #CLUSTER_HEALTH_TIMEOUT_PROPERTY}); при истечении
     * срока бросает исключение, как и стоковый {@code OpenSearchRunner.ensureYellow}.
     */
    private static void waitForYellow(OpenSearchRunner openSearchRunner) {
        final int timeoutSec = Integer.getInteger(CLUSTER_HEALTH_TIMEOUT_PROPERTY, DEFAULT_CLUSTER_HEALTH_TIMEOUT_SEC);
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec);
        int waited = 0;
        while (true) {
            final ClusterHealthResponse health = openSearchRunner.client().admin().cluster()
                    .health(Requests.clusterHealthRequest()
                            .waitForNoRelocatingShards(true)
                            .waitForYellowStatus()
                            .waitForEvents(Priority.LANGUID)
                            .timeout(CLUSTER_HEALTH_POLL_SEC + "s"))
                    .actionGet();
            if (!health.isTimedOut()) {
                if (waited > 0) {
                    LOGGER.info("Index reached yellow status after {}s.", waited);
                }
                return;
            }
            if (System.nanoTime() - deadline >= 0) {
                throw new IllegalStateException(
                        "Index failed to reach yellow status within " + timeoutSec + "s. Exiting...");
            }
            waited += CLUSTER_HEALTH_POLL_SEC;
            if (waited % 30 == 0) {
                LOGGER.warn("Index is not yellow yet ({}s of {}s): the disk may be busy, waiting.",
                        waited, timeoutSec);
            }
        }
    }

    public void waitForReady() throws IOException {
        getClient().cluster().health(h -> h.waitForStatus(HealthStatus.Yellow));
    }

    public void refreshIndexes() throws IOException {
        waitForReady();
        getClient().indices().refresh(r -> r.index(PhotonIndex.NAME));
    }

    public void mergeSegments() {
        var client = getClient();
        try {
            LOGGER.info("Merging segments.");
            try {
                client.indices().forcemerge(m -> m
                        .waitForCompletion(false)
                        .index(PhotonIndex.NAME));
            } catch (RuntimeException e) {
                // Work around a bug in opensearch-java where the response
                // isn't unpacked properly.
                // https://github.com/opensearch-project/opensearch-java/issues/2147
                if (!(e.getCause() instanceof MissingRequiredPropertyException)) {
                    throw e;
                }
            }
            while (true) {
                var tasks = client.tasks().list(l -> l
                        .groupBy(GroupBy.None)
                        .actions("indices:admin/forcemerge")
                        .waitForCompletion(false)).tasks();
                if (tasks == null || tasks.groupedByNone().isEmpty()) {
                    LOGGER.info("Forcemerge completed.");
                    break;
                } else {
                    for (var ti : tasks.groupedByNone()) {
                        LOGGER.info("Still running: {}", ti.action());
                    }
                    TimeUnit.SECONDS.sleep(1);
                }
            }
            } catch (IOException | InterruptedException e) {
            LOGGER.warn("Could not force-merge database.");
        }
    }

    public void shutdown() {
        if (runner != null) {
            try {
                LOGGER.info("Shutting down OpenSearch runner");
                runner.close();
            } catch (IOException e) {
                LOGGER.error("IO error on closing database", e);
            }
        }
    }

    public void recreateIndex(DatabaseProperties dbProperties, List<String> normalizationFilters) throws IOException {
        // delete any existing data
        var client = getClient();
        if (client.indices().exists(e -> e.index(PhotonIndex.NAME)).value()) {
            client.indices().delete(d -> d.index(PhotonIndex.NAME));
        }

        new IndexSettingBuilder()
                .setShards(5)
                .createIndex(client, PhotonIndex.NAME, normalizationFilters);

        new IndexMapping(dbProperties.getReverseOnly()).putMapping(client, PhotonIndex.NAME);
        dbProperties.setSynonymFiltersAvailable(true);

        saveToDatabase(dbProperties);
    }

    public void updateIndexSettings(@Nullable ConfigSynonyms synonyms) throws IOException {
        // This ensures we are on the right version. Do not mess with the
        // database if the version does not fit.
        var dbProperties = loadFromDatabase();

        if (dbProperties.getSynonymsInstalled()) {
            dbProperties.setSynonymFiltersAvailable(true);
        }

        if (dbProperties.getSynonymsInstalled() || synonyms != null) {
            if (synonyms != null && !dbProperties.getSynonymFiltersAvailable()) {
                LOGGER.error("""
                        This database cannot add synonyms on the fly.

                        You either need to reimport the database with the current version of Photon
                        or run 'photon serve' once with synonyms enabled using Photon 1.3.0.
                        """);
                throw new UsageException("Database does not support synonyms.");
            }

            try {
                (new IndexSettingBuilder(synonyms)).updateIndex(getClient(), PhotonIndex.NAME);
            } catch (OpenSearchException ex) {
                closeClientQuietly();
                throw new UsageException("Could not install synonyms: " + ex.getMessage());
            }

            dbProperties.setSynonymsInstalled(synonyms != null);
            saveToDatabase(dbProperties);
        }
    }

    private void closeClientQuietly() {
        try {
            transport.close();
        } catch (Exception e) {
            LOGGER.warn("Error closing OpenSearch client transport", e);
        }
    }

    public void saveToDatabase(DatabaseProperties dbProperties) throws IOException {
        getClient().indices().putMapping(m -> m
                .index(PhotonIndex.NAME)
                .meta(PhotonIndex.META_DB_PROPERTIES, JsonData.of(dbProperties)));
    }

    public DatabaseProperties loadFromDatabase() throws IOException {
        var meta = getClient().indices()
                .getMapping(m -> m.index(PhotonIndex.NAME))
                .get(PhotonIndex.NAME)
                .mappings()
                .meta();

        if (!meta.containsKey(PhotonIndex.META_DB_PROPERTIES)) {
            throw new UsageException("Cannot access property meta data. Database too old?");
        }

        final var mapper = JsonMapper.builder()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                .build();
        return meta.get(PhotonIndex.META_DB_PROPERTIES).to(DatabaseProperties.class, new JacksonJsonpMapper(mapper));
    }

    public Importer createImporter(DatabaseProperties dbProperties, AnalyzerConfig analyzerConfig, int maxConcurrentRequests, boolean tuneRefresh) {
        photonDocSerializer.configure(dbProperties, analyzerConfig);
        var importer = new OpenSearchImporter(transport, maxConcurrentRequests);
        if (tuneRefresh) {
            importer.disableRefresh();
        }
        return importer;
    }

    public Updater createUpdater(DatabaseProperties dbProperties, AnalyzerConfig analyzerConfig) {
        photonDocSerializer.configure(dbProperties, analyzerConfig);
        return new de.komoot.photon.opensearch.Updater(transport);
    }

    public SearchHandler<SimpleSearchRequest> createSearchHandler(int queryTimeoutSec, @Nullable ConfigSynonyms synonyms) {
        return createSearchHandler(queryTimeoutSec, null, synonyms);
    }

    public SearchHandler<SimpleSearchRequest> createSearchHandler(int queryTimeoutSec,
                                                                  @Nullable NameNormalizer nameNormalizer) {
        return createSearchHandler(queryTimeoutSec, nameNormalizer, null);
    }

    public SearchHandler<SimpleSearchRequest> createSearchHandler(int queryTimeoutSec,
                                                                  @Nullable NameNormalizer nameNormalizer,
                                                                  @Nullable ConfigSynonyms synonyms) {
        return new OpenSearchSearchHandler(getClient(), queryTimeoutSec, nameNormalizer, synonyms);
    }

    public SearchHandler<StructuredSearchRequest> createStructuredSearchHandler(int queryTimeoutSec) {
        return new OpenSearchStructuredSearchHandler(getClient(), queryTimeoutSec);
    }

    public SearchHandler<ReverseRequest> createReverseHandler(int queryTimeoutSec) {
        return new OpenSearchReverseHandler(getClient(), queryTimeoutSec);
    }

    public OpenSearchClient getClient() {
        return new OpenSearchClient(transport);
    }
}
