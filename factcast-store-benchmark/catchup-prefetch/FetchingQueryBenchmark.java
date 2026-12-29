/*
 * Copyright © 2017-2026 factcast.org
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.factcast.store.internal.catchup.tools.fetching;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import java.sql.*;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.factcast.store.internal.PgConstants;
import org.factcast.store.internal.rowmapper.PgFactExtractor;
import org.factcast.test.PostgresVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.LoggerFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

@EnabledIfSystemProperty(named = "fetch.benchmark", matches = "true")
class FetchingQueryBenchmark {
  private static final String QUERY =
      "SELECT " + PgConstants.PROJECTION_FACT + " FROM benchmark_facts ORDER BY ser";
  private static final int WARMUPS = 3;
  private static final int SAMPLES = 9;
  private final int rows = Integer.getInteger("fetch.rows", 10_000);
  private final int payloadBytes = Integer.getInteger("fetch.payloadBytes", 8192);

  @Test
  void compareFullScans() throws SQLException {
    String url = System.getenv("pg_url");
    if (url != null) {
      try (Connection connection = DriverManager.getConnection(url)) {
        benchmark(connection);
      }
    } else {
      try (var postgres = new PostgreSQLContainer("postgres:" + PostgresVersion.get())) {
        postgres.start();
        try (Connection connection = postgres.createConnection("")) {
          benchmark(connection);
        }
      }
    }
  }

  private void benchmark(Connection connection) throws SQLException {
    connection.setAutoCommit(false);
    seedFacts(connection);
    System.out.printf(
        "PostgreSQL %s, JDBC %s, Java %s, rows=%d, payloadBytes=%d, samples=%d%n",
        connection.getMetaData().getDatabaseProductVersion(),
        connection.getMetaData().getDriverVersion(),
        Runtime.version(),
        rows,
        payloadBytes,
        SAMPLES);

    // Test logging otherwise writes two trace messages per async page.
    Logger logger = (Logger) LoggerFactory.getLogger(PreFetchingQuery.class);
    Level previous = logger.getLevel();
    logger.setLevel(Level.WARN);
    try {
      for (int pageSize : parameters("fetch.pages", "50,500")) {
        for (int workMicros : parameters("fetch.workMicros", "0,2,5,10,50")) {
          compare(connection, pageSize, workMicros);
        }
      }
    } finally {
      logger.setLevel(previous);
    }
  }

  private void seedFacts(Connection connection) throws SQLException {
    if (rows <= 0 || payloadBytes < 0) {
      throw new IllegalArgumentException("Expected positive rows and non-negative payloadBytes");
    }
    try (PreparedStatement seed =
        connection.prepareStatement(
            """
            CREATE TEMP TABLE benchmark_facts AS
            SELECT i::bigint AS ser,
                   jsonb_build_object('id', lpad(to_hex(i), 32, '0')::uuid,
                                      'ns', 'bench', 'type', 'Created', 'version', 1,
                                      'aggIds', jsonb_build_array('e54a1906-4aec-40fa-a9b9-7211487b25ca')) AS header,
                   jsonb_build_object('data', repeat('x', ?)) AS payload
            FROM generate_series(1, ?) AS i
            """)) {
      seed.setInt(1, payloadBytes);
      seed.setInt(2, rows);
      seed.execute();
    }
    try (Statement statement = connection.createStatement()) {
      statement.execute("CREATE UNIQUE INDEX ON benchmark_facts (ser)");
      statement.execute("ANALYZE benchmark_facts");
    }
    connection.commit();
  }

  private int[] parameters(String name, String defaults) {
    return Arrays.stream(System.getProperty(name, defaults).split(","))
        .mapToInt(Integer::parseInt)
        .toArray();
  }

  private void compare(Connection connection, int pageSize, int workMicros) throws SQLException {
    if (pageSize <= 0 || workMicros < 0) {
      throw new IllegalArgumentException("Expected positive page size and non-negative workMicros");
    }
    // Reproduce the former async behavior in the same run to isolate the fetch-size change.
    var variants =
        new Variant[] {
          new Variant("sync", FetchingQuery.sync(), pageSize),
          new Variant("asyncHalfJdbc", FetchingQuery.async(), Math.max(1, pageSize / 2)),
          new Variant("async", FetchingQuery.async(), pageSize)
        };
    long[][] times = new long[variants.length][SAMPLES];
    for (int round = -WARMUPS; round < SAMPLES; round++) {
      // Rotate the starting point to give each variant equal time in each position.
      for (int offset = 0; offset < variants.length; offset++) {
        int index = Math.floorMod(round + offset, variants.length);
        long elapsed = scan(connection, variants[index], workMicros);
        if (round >= 0) times[index][round] = elapsed;
      }
    }

    for (int i = 1; i < variants.length; i++) {
      int wins = 0;
      for (int round = 0; round < SAMPLES; round++) {
        if (times[i][round] < times[0][round]) wins++;
      }
      System.out.printf(
          Locale.ROOT,
          "page=%d workUs=%d %-14s syncMs=%.2f asyncMs=%.2f speedup=%.3fx wins=%d/%d%n",
          pageSize,
          workMicros,
          variants[i].name(),
          median(times[0]) / 1e6,
          median(times[i]) / 1e6,
          (double) median(times[0]) / median(times[i]),
          wins,
          SAMPLES);
    }
  }

  private long median(long[] times) {
    return Arrays.stream(times).sorted().toArray()[SAMPLES / 2];
  }

  private long scan(Connection connection, Variant variant, int workMicros) throws SQLException {
    var processor = new Processor(TimeUnit.MICROSECONDS.toNanos(workMicros));
    try (PreparedStatement statement = connection.prepareStatement(QUERY)) {
      statement.setFetchSize(variant.pageSize());
      long start = System.nanoTime();
      int count = variant.query().executeAndProcess(statement, processor);
      long elapsed = System.nanoTime() - start;
      assertEquals(rows, count);
      assertEquals(rows, processor.processed);
      connection.commit();
      return elapsed;
    }
  }

  private record Variant(String name, FetchingQuery query, int pageSize) {}

  private static class Processor implements FetchingQuery.RowProcessor {
    private final AtomicLong serial = new AtomicLong();
    private final PgFactExtractor extractor = new PgFactExtractor(serial);
    private final long workNanos;
    private int processed;

    private Processor(long workNanos) {
      this.workNanos = workNanos;
    }

    @Override
    public void process(ResultSet row) throws SQLException {
      var fact = extractor.mapRow(row, processed);
      processed++;
      if (serial.get() != processed || fact.id().getLeastSignificantBits() != processed) {
        throw new AssertionError("Unexpected fact at row " + processed);
      }
      if (workNanos > 0) {
        // Model downstream processing without the scheduling delay of a sleep per row.
        long start = System.nanoTime();
        while (System.nanoTime() - start < workNanos) {
          Thread.onSpinWait();
        }
      }
    }
  }
}
