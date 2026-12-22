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
import org.apache.fluss.server.testutils.FlussClusterExtension;
import org.apache.fluss.testutils.TestTableNames;
import org.apache.fluss.types.DataTypes;
import org.apache.fluss.utils.clock.ManualClock;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.apache.fluss.testutils.DataTestUtils.row;
import static org.assertj.core.api.Assertions.assertThat;

/** Exercises both the checkpoint and WAL parts of a sliced deduplication index. */
class DedupSlicesITCase {
    private static final ManualClock CLOCK = new ManualClock(1800000000000L);

    @RegisterExtension
    static final FlussClusterExtension CLUSTER =
            FlussClusterExtension.builder()
                    .setNumOfTabletServers(3)
                    .setClusterConf(configuration())
                    .setClock(CLOCK)
                    .build();

    private static Configuration configuration() {
        Configuration conf = new Configuration();
        conf.setInt(ConfigOptions.DEFAULT_REPLICATION_FACTOR, 3);
        conf.setInt(ConfigOptions.KV_DEDUP_TIME_SLICES, 2);
        conf.set(ConfigOptions.KV_SNAPSHOT_INTERVAL, Duration.ofDays(1));
        return conf;
    }

    @Test
    void testFailoverWithFrozenAndActiveWindows() throws Exception {
        TablePath path = new TestTableNames().tablePath("dedup_slices", "events");
        try (Connection c = ConnectionFactory.createConnection(CLUSTER.getClientConfig());
                Admin admin = c.getAdmin()) {
            admin.createDatabase(path.getDatabaseName(), DatabaseDescriptor.EMPTY, true).get();
            admin.createTable(
                            path,
                            TableDescriptor.builder()
                                    .schema(
                                            Schema.newBuilder()
                                                    .column("id", DataTypes.STRING().copy(false))
                                                    .column("payload", DataTypes.STRING())
                                                    .build())
                                    .property(ConfigOptions.TABLE_DEDUP_KEYS, "id")
                                    .property(ConfigOptions.TABLE_DEDUP_TTL, Duration.ofMinutes(20))
                                    .distributedBy(1)
                                    .build(),
                            false)
                    .get();
            TableBucket bucket = new TableBucket(admin.getTableInfo(path).get().getTableId(), 0);
            CLUSTER.waitUntilAllReplicaReady(bucket);
            try (Table table = c.getTable(path)) {
                AppendWriter writer = table.newAppend().createWriter();
                send(writer, "a", "first");
                CLOCK.advanceTime(Duration.ofMinutes(10));
                send(writer, "b", "second");
                CLUSTER.triggerAndWaitSnapshot(path);
                assertThat(
                                CLUSTER.waitAndGetLeaderReplica(bucket)
                                        .getKvTablet()
                                        .getRocksDBKv()
                                        .hasDedupSlices())
                        .isTrue();
                send(writer, "c", "wal");
            }
            int leader = CLUSTER.waitAndGetLeader(bucket);
            CLUSTER.stopTabletServer(leader);
            try (Connection fresh = ConnectionFactory.createConnection(CLUSTER.getClientConfig());
                    Table recovered = fresh.getTable(path)) {
                CLUSTER.waitAndGetLeaderReplica(bucket);
                AppendWriter next = recovered.newAppend().createWriter();
                send(next, "a", "from-snapshot");
                send(next, "c", "from-log");
                CLOCK.advanceTime(Duration.ofMinutes(19));
                send(next, "a", "still-in-window");
                CLOCK.advanceTime(Duration.ofMinutes(1));
                send(next, "a", "again");
                send(next, "b", "not-expired");
                send(next, "c", "not-expired");
                long end =
                        CLUSTER.waitAndGetLeaderReplica(bucket).getLogTablet().localLogEndOffset();
                try (LogScanner scanner = recovered.newScan().createLogScanner()) {
                    scanner.subscribe(0, 0L);
                    assertThat(DedupLogTableITCase.pollThrough(scanner, bucket, end))
                            .extracting(r -> r.getRow().getString(1).toString())
                            .containsExactly("first", "second", "wal", "again");
                }
            } finally {
                CLUSTER.startTabletServer(leader);
            }
        }
    }

    private static void send(AppendWriter writer, String key, String payload) throws Exception {
        writer.append(row(key, payload)).get(30, TimeUnit.SECONDS);
    }
}
