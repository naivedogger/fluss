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

import org.apache.fluss.server.kv.prewrite.KvPreWriteBuffer.Key;
import org.apache.fluss.utils.ExceptionUtils;
import org.apache.fluss.utils.concurrent.ExecutorThreadFactory;

import javax.annotation.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.apache.fluss.utils.Preconditions.checkArgument;

/** Shared by all deduplication tablets of a server. The caller retains the bucket write lock. */
final class KvDedupLookup implements AutoCloseable {
    static final int MAX_BATCH = 4096;
    private static final int MIN_KEYS_PER_READ = 128;
    private final int parallelism;
    @Nullable private final ThreadPoolExecutor workers;

    KvDedupLookup(int parallelism) {
        checkArgument(
                parallelism >= 1 && parallelism <= 4, "kv.dedup.multi-get.parallelism must be 0-4");
        this.parallelism = parallelism;
        // No backlog behind another bucket while holding its write lock. Also run inline on
        // shutdown: discarding an already submitted read would leave its caller waiting forever.
        this.workers =
                parallelism == 1
                        ? null
                        : new ThreadPoolExecutor(
                                0,
                                parallelism - 1,
                                30L,
                                TimeUnit.SECONDS,
                                new SynchronousQueue<>(),
                                new ExecutorThreadFactory("kv-dedup-read"),
                                (read, pool) -> read.run());
    }

    boolean[] duplicates(KvStateAccessor state, List<Key> keys) throws Exception {
        boolean[] skip = new boolean[keys.size()];
        int[] positions = new int[keys.size()];
        List<byte[]> query = new ArrayList<>(keys.size());
        Set<Key> seen = new HashSet<>(keys.size() * 2);
        for (int i = 0; i < keys.size(); i++) {
            Key key = keys.get(i);
            if (!seen.add(key)) {
                skip[i] = true;
                continue;
            }
            KvStateLookupResult buffered = state.lookupPreWriteBuffer(key);
            if (buffered.status() == KvStateLookupResult.Status.NOT_FOUND) {
                positions[query.size()] = i;
                query.add(key.get());
            } else {
                skip[i] = buffered.isPresent();
            }
        }

        if (query.isEmpty()) {
            return skip;
        }
        int parts = Math.min(parallelism, query.size() / MIN_KEYS_PER_READ);
        if (workers == null || parts < 2) {
            read(state, query, 0, positions, skip);
            return skip;
        }
        CompletableFuture<?>[] reads = new CompletableFuture<?>[parts];
        for (int i = 0; i < parts; i++) {
            int from = i * query.size() / parts;
            int to = (i + 1) * query.size() / parts;
            CompletableFuture<Void> done = new CompletableFuture<>();
            reads[i] = done;
            Runnable task =
                    () -> {
                        try {
                            read(state, query.subList(from, to), from, positions, skip);
                            done.complete(null);
                        } catch (Throwable t) {
                            done.completeExceptionally(t);
                        }
                    };
            if (i == parts - 1) {
                task.run();
            } else {
                try {
                    workers.execute(task);
                } catch (Throwable failure) {
                    done.completeExceptionally(failure);
                }
            }
        }
        // Even on failure, drain every JNI read before rollback or releasing the lock. Closing
        // the tablet can otherwise destroy the DB while a worker is still using it.
        try {
            CompletableFuture.allOf(reads).join();
        } catch (CompletionException failure) {
            ExceptionUtils.rethrowException(failure.getCause(), "Deduplication lookup failed");
        }
        return skip;
    }

    private static void read(
            KvStateAccessor state, List<byte[]> keys, int from, int[] positions, boolean[] skip)
            throws IOException {
        List<byte[]> values = state.multiGetDedupKeys(keys);
        if (values.size() != keys.size()) {
            throw new IOException("Incomplete RocksDB MultiGet result");
        }
        for (int i = 0; i < values.size(); i++) {
            skip[positions[from + i]] = values.get(i) != null;
        }
    }

    @Override
    public void close() {
        if (workers != null) {
            workers.shutdown();
        }
    }
}
