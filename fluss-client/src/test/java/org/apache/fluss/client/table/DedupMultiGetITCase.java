/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.fluss.client.table;

import org.apache.fluss.client.Connection;
import org.apache.fluss.client.ConnectionFactory;
import org.apache.fluss.client.admin.Admin;
import org.apache.fluss.client.table.scanner.log.LogScanner;
import org.apache.fluss.client.table.writer.AppendWriter;
import org.apache.fluss.config.ConfigOptions;
import org.apache.fluss.config.Configuration;
import org.apache.fluss.metadata.DatabaseDescriptor;
import org.apache.fluss.metadata.Schema;
import org.apache.fluss.metadata.TableBucket;
import org.apache.fluss.metadata.TableDescriptor;
import org.apache.fluss.metadata.TablePath;
import org.apache.fluss.record.LogRecord;
import org.apache.fluss.server.testutils.FlussClusterExtension;
import org.apache.fluss.testutils.TestTableNames;
import org.apache.fluss.types.DataTypes;

import io.github.fluss_contrib.rocksdb.TickerType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.List;

import static org.apache.fluss.testutils.DataTestUtils.row;
import static org.assertj.core.api.Assertions.assertThat;

/** Mixed old and new keys across a lookup chunk boundary and a leader change. */
class DedupMultiGetITCase {
    @RegisterExtension
    static final FlussClusterExtension CLUSTER =
            FlussClusterExtension.builder()
                    .setNumOfTabletServers(3)
                    .setClusterConf(configuration())
                    .build();

    private static Configuration configuration() {
        Configuration conf = new Configuration();
        conf.setInt(ConfigOptions.DEFAULT_REPLICATION_FACTOR, 3);
        conf.setInt(ConfigOptions.KV_DEDUP_MULTI_GET_PARALLELISM, 4);
        conf.set(ConfigOptions.KV_PARTITIONED_INDEX_FILTERS, true);
        conf.set(ConfigOptions.KV_BLOOM_FILTER_BITS_PER_KEY, 14.0);
        return conf;
    }

    @Test
    void testDedupAcrossChunksAndRecovery() throws Exception {
        TablePath path = new TestTableNames().tablePath("dedup_multi", "events");
        Configuration client = CLUSTER.getClientConfig();
        client.set(ConfigOptions.CLIENT_WRITER_BATCH_TIMEOUT, Duration.ofSeconds(10));
        try (Connection c = ConnectionFactory.createConnection(client);
                Admin admin = c.getAdmin()) {
            admin.createDatabase(path.getDatabaseName(), DatabaseDescriptor.EMPTY, true).get();
            admin.createTable(
                            path,
                            TableDescriptor.builder()
                                    .schema(
                                            Schema.newBuilder()
                                                    .column("id", DataTypes.INT().copy(false))
                                                    .column("value", DataTypes.INT())
                                                    .build())
                                    .property(ConfigOptions.TABLE_DEDUP_KEYS, "id")
                                    .property(ConfigOptions.TABLE_DEDUP_TTL, Duration.ofHours(24))
                                    .distributedBy(1)
                                    .build(),
                            false)
                    .get();
            TableBucket bucket = new TableBucket(admin.getTableInfo(path).get().getTableId(), 0);
            CLUSTER.waitUntilAllReplicaReady(bucket);
            try (Table table = c.getTable(path)) {
                AppendWriter writer = table.newAppend().createWriter();
                writer.append(row(0, 0));
                writer.flush();
                CLUSTER.triggerAndWaitSnapshot(path);
                for (int i = 0; i < 4096; i++) {
                    writer.append(row(i, i + 1));
                }
                writer.append(row(1, -1));
                writer.append(row(4096, 4098));
                writer.flush();
                // The default single-Get path produces the same rows. Check that the server
                // actually received and applied the experimental configuration.
                assertThat(
                                CLUSTER.waitAndGetLeaderReplica(bucket)
                                        .getKvTablet()
                                        .getRocksDBKv()
                                        .getStatistics()
                                        .getTickerCount(TickerType.NUMBER_MULTIGET_KEYS_READ))
                        .isGreaterThanOrEqualTo(4096L);
            }
            int leader = CLUSTER.waitAndGetLeader(bucket);
            CLUSTER.stopTabletServer(leader);
            try (Connection fresh = ConnectionFactory.createConnection(client);
                    Table table = fresh.getTable(path)) {
                CLUSTER.waitAndGetLeaderReplica(bucket);
                AppendWriter writer = table.newAppend().createWriter();
                writer.append(row(0, -1));
                writer.append(row(4096, -1));
                writer.append(row(4097, 4101));
                writer.flush();
                try (LogScanner scan = table.newScan().createLogScanner()) {
                    scan.subscribe(0, 0L);
                    List<LogRecord> records = DedupLogTableITCase.pollThrough(scan, bucket, 4102L);
                    assertThat(records).hasSize(4098);
                    for (int i = 0; i < records.size(); i++) {
                        LogRecord record = records.get(i);
                        assertThat(record.getRow().getInt(0)).isEqualTo(i);
                        assertThat(record.getRow().getInt(1)).isEqualTo((int) record.logOffset());
                    }
                }
            } finally {
                CLUSTER.startTabletServer(leader);
            }
        }
    }
}
