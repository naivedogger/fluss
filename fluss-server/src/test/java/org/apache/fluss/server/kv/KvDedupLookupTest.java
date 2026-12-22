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

package org.apache.fluss.server.kv;

import org.apache.fluss.row.encode.KvKeyLayout;
import org.apache.fluss.server.kv.prewrite.KvPreWriteBuffer;
import org.apache.fluss.server.kv.prewrite.KvPreWriteBuffer.Key;
import org.apache.fluss.server.kv.rocksdb.RocksDBKv;
import org.apache.fluss.server.metrics.group.TestingMetricGroups;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KvDedupLookupTest {
    private final RocksDBKv kv = mock(RocksDBKv.class);
    private final KvStateAccessor state =
            new KvStateAccessor(
                    new KvPreWriteBuffer(TestingMetricGroups.TABLET_SERVER_METRICS),
                    kv,
                    false,
                    KvKeyLayout.PLAIN);

    private static List<Key> keys(int n) {
        List<Key> keys = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            keys.add(Key.of(new byte[] {(byte) (i >>> 8), (byte) i}));
        }
        return keys;
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 4})
    void mapsHitsToInputPositions(int parallelism) throws Exception {
        List<Key> keys = keys(1027);
        state.insert(keys.get(3), new byte[] {1}, 0);
        keys.set(901, Key.of(keys.get(1).get().clone()));
        when(kv.multiGet(anyList()))
                .thenAnswer(
                        call -> {
                            List<byte[]> candidates = call.getArgument(0);
                            List<byte[]> result = new ArrayList<>();
                            for (byte[] key : candidates) {
                                result.add((key[1] & 3) == 0 ? new byte[] {1} : null);
                            }
                            return result;
                        });
        try (KvDedupLookup lookup = new KvDedupLookup(parallelism)) {
            boolean[] skip = lookup.duplicates(state, keys);
            for (int i = 0; i < keys.size(); i++) {
                assertThat(skip[i]).as("offset %s", i).isEqualTo(i % 4 == 0 || i == 3 || i == 901);
            }
        }
    }

    @Test
    void waitsForConcurrentReadOnFailure() throws Exception {
        Thread caller = Thread.currentThread();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch failing = new CountDownLatch(1);
        AtomicBoolean finished = new AtomicBoolean();
        when(kv.multiGet(anyList()))
                .thenAnswer(
                        call -> {
                            if (Thread.currentThread() == caller) {
                                assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                                failing.countDown();
                                throw new IOException("lookup failed");
                            }
                            started.countDown();
                            assertThat(failing.await(10, TimeUnit.SECONDS)).isTrue();
                            finished.set(true);
                            return Collections.nCopies(128, null);
                        });
        try (KvDedupLookup lookup = new KvDedupLookup(2)) {
            assertThatThrownBy(() -> lookup.duplicates(state, keys(256)))
                    .isInstanceOf(IOException.class)
                    .hasMessage("lookup failed");
            assertThat(finished.get()).isTrue();
        }
    }
}
