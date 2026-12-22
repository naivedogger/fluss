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

package org.apache.fluss.server.kv.rocksdb;

import org.apache.fluss.config.ConfigOptions;
import org.apache.fluss.config.Configuration;
import org.apache.fluss.metrics.SimpleCounter;
import org.apache.fluss.metrics.util.TestHistogram;
import org.apache.fluss.row.encode.KvValueLayout;
import org.apache.fluss.server.kv.KvManager;
import org.apache.fluss.utils.clock.ManualClock;

import io.github.fluss_contrib.rocksdb.Checkpoint;
import io.github.fluss_contrib.rocksdb.LiveFileMetaData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Checks the sliced marker path including native RocksDB checkpoints. */
class DedupSlicesTest {
    @TempDir Path dir;
    private final Queue<Runnable> compactions = new ArrayDeque<>();
    private boolean rejectCompactions;
    private final ManualClock clock = new ManualClock(1000L);
    private final byte[] first = {1};
    private final byte[] second = {2};

    @Test
    void testSealedSliceAndLateFlush() throws Exception {
        try (RocksDBKv kv = open(dir, 2)) {
            put(kv, first, 1100);
            clock.advanceTime(500, TimeUnit.MILLISECONDS);
            kv.prepareDedupAppend();
            assertThat(kv.containsKey(first)).isTrue();
            compactions.remove().run();
            assertThat(kv.containsKey(first)).isTrue();
            assertThat(kv.containsKey(second)).isFalse();

            // Both belong to [1000, 1500), even though the second flush arrives later.
            put(kv, second, 1499);
            assertThat(kv.containsKey(second)).isTrue();
            kv.prepareDedupAppend();
            compactions.remove().run();
            // Both the original write and the late flush must land outside L0 in the same level.
            assertThat(kv.getDb().getLiveFilesMetaData())
                    .extracting(LiveFileMetaData::level)
                    .isNotEmpty()
                    .doesNotContain(0)
                    .containsOnly(kv.getDb().numberLevels() - 1);
            assertThat(kv.containsKey(second)).isTrue();
            clock.advanceTime(999, TimeUnit.MILLISECONDS);
            kv.prepareDedupAppend();
            assertThat(kv.containsKey(first)).isTrue();
            clock.advanceTime(1, TimeUnit.MILLISECONDS);
            kv.prepareDedupAppend();
            assertThat(kv.containsKey(first)).isFalse();
            assertThat(kv.containsKey(second)).isFalse();
        }
    }

    @Test
    void testRejectedCompactionFallsBackToExactLookup() throws Exception {
        rejectCompactions = true;
        try (RocksDBKv kv = open(dir, 2)) {
            put(kv, first, 1000);
            clock.advanceTime(500, TimeUnit.MILLISECONDS);
            kv.prepareDedupAppend();
            put(kv, second, 1500);
            assertThat(kv.containsKey(first)).isTrue();
            assertThat(kv.containsKey(second)).isTrue();
        }
    }

    @Test
    void testRetireWhileCompactionQueued() throws Exception {
        try (RocksDBKv kv = open(dir, 2)) {
            put(kv, first, 1000);
            clock.advanceTime(500, TimeUnit.MILLISECONDS);
            kv.prepareDedupAppend();
            clock.advanceTime(1000, TimeUnit.MILLISECONDS);
            kv.prepareDedupAppend();
            assertThat(kv.containsKey(first)).isFalse();
            compactions.remove().run();
            put(kv, first, 2500);
            assertThat(kv.containsKey(first)).isTrue();
        }
    }

    @Test
    void testMetricsIncludeSliceFiles() throws Exception {
        try (RocksDBKv kv = open(dir, 2)) {
            put(kv, first, 1000);
            // Native checkpoints flush all column families, not just default.
            try (Checkpoint checkpoint = Checkpoint.create(kv.getDb())) {
                checkpoint.createCheckpoint(dir.resolve("copy").toString());
            }
            assertThat(kv.liveSstFilesSize()).isPositive();
            assertThat(kv.createStatistics(null).getNumFilesAtLevel0()).isPositive();
            clock.advanceTime(1500, TimeUnit.MILLISECONDS);
            kv.prepareDedupAppend();
            assertThat(kv.liveSstFilesSize()).isZero();
        }
    }

    @Test
    void testCheckpointAndReplayAcrossWindows() throws Exception {
        Path restored = dir.resolve("restored");
        Files.createDirectories(restored);
        try (RocksDBKv kv = open(dir.resolve("leader"), 2)) {
            put(kv, first, 1000);
            put(kv, second, 1500);
            clock.advanceTime(600, TimeUnit.MILLISECONDS);
            kv.prepareDedupAppend();
            try (Checkpoint checkpoint = Checkpoint.create(kv.getDb())) {
                checkpoint.createCheckpoint(restored.resolve("db").toString());
            }
        }
        // A queued compaction must not touch the old native handle after the leader closes.
        compactions.remove().run();
        try (RocksDBKv kv = open(restored, 2)) {
            kv.prepareDedupAppend();
            assertThat(kv.containsKey(first)).isTrue();
            assertThat(kv.containsKey(second)).isTrue();
            compactions.remove().run();
            clock.advanceTime(900, TimeUnit.MILLISECONDS);
            kv.prepareDedupAppend();
            assertThat(kv.containsKey(first)).isFalse();
            assertThat(kv.containsKey(second)).isTrue();
            put(kv, first, 2500);
            compactions.remove().run();
            clock.advanceTime(500, TimeUnit.MILLISECONDS);
            kv.prepareDedupAppend();
            assertThat(kv.containsKey(first)).isTrue();
            assertThat(kv.containsKey(second)).isFalse();
        }
    }

    @Test
    void testDefaultFamilyStillParticipatesAfterUpgrade() throws Exception {
        try (RocksDBKv legacy = open(dir, 0)) {
            put(legacy, first, 1000);
        }
        try (RocksDBKv upgraded = open(dir, 2)) {
            put(upgraded, second, 1500);
            assertThat(upgraded.containsKey(first)).isTrue();
            assertThat(upgraded.containsKey(second)).isTrue();
        }
    }

    private RocksDBKv open(Path path, int count) throws Exception {
        Configuration config = new Configuration();
        config.set(ConfigOptions.KV_BLOOM_FILTER_BITS_PER_KEY, 14.0);
        config.setInt(ConfigOptions.KV_DEDUP_TIME_SLICES, count);
        RocksDBResourceContainer resources =
                new RocksDBResourceContainer(
                        config, path.toFile(), true, KvManager.getDefaultRateLimiter());
        RocksDBKvBuilder builder =
                new RocksDBKvBuilder(path.toFile(), resources, resources.getColumnOptions());
        builder.configureDedupSlices(
                Duration.ofSeconds(1),
                config,
                clock,
                task -> {
                    if (rejectCompactions) {
                        throw new RejectedExecutionException();
                    }
                    compactions.add(task);
                });
        return builder.build();
    }

    private static void put(RocksDBKv kv, byte[] key, long timestamp) throws Exception {
        byte[] value = new byte[9];
        value[8] = 1;
        KvValueLayout.TAGGED.writeValueTag(value, timestamp);
        try (RocksDBWriteBatchWrapper writer =
                kv.newNoSlowdownWriteBatch(1024, new SimpleCounter(), new TestHistogram())) {
            writer.put(key, value);
            writer.flush();
        }
    }
}
