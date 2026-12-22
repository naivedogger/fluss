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

import org.apache.fluss.memory.MemorySegment;
import org.apache.fluss.rocksdb.RocksDBOperationUtils;
import org.apache.fluss.row.encode.KvValueLayout;
import org.apache.fluss.server.utils.ResourceGuard;
import org.apache.fluss.utils.ArrayUtils;
import org.apache.fluss.utils.IOUtils;
import org.apache.fluss.utils.clock.Clock;

import io.github.fluss_contrib.rocksdb.ColumnFamilyDescriptor;
import io.github.fluss_contrib.rocksdb.ColumnFamilyHandle;
import io.github.fluss_contrib.rocksdb.ColumnFamilyOptions;
import io.github.fluss_contrib.rocksdb.CompactRangeOptions;
import io.github.fluss_contrib.rocksdb.CompactionStyle;
import io.github.fluss_contrib.rocksdb.DBOptions;
import io.github.fluss_contrib.rocksdb.FlushOptions;
import io.github.fluss_contrib.rocksdb.LevelMetaData;
import io.github.fluss_contrib.rocksdb.MutableColumnFamilyOptions;
import io.github.fluss_contrib.rocksdb.Options;
import io.github.fluss_contrib.rocksdb.RocksDB;
import io.github.fluss_contrib.rocksdb.RocksDBException;
import io.github.fluss_contrib.rocksdb.RocksIterator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import static org.apache.fluss.utils.Preconditions.checkArgument;

/**
 * A column family per commit-time window of a deduplicating log. The exclusive window end is part
 * of the CF name, so native checkpoints alone carry the directory of live windows. Reads and batch
 * staging are serialized by the tablet write lock (or single-threaded replay). The monitor protects
 * CF lifetimes against metric sampling and asynchronous compaction.
 */
final class DedupSlices implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(DedupSlices.class);
    private static final String PREFIX = "dedup-v1-";

    private final long ttl;
    private final long width;
    private final Clock clock;
    private final Executor executor;
    private final ColumnFamilyOptions options;
    private final List<Slice> slices = new ArrayList<>();

    private RocksDB db;
    private ResourceGuard guard;
    private boolean legacy;
    private volatile long nextCheck = Long.MIN_VALUE;

    DedupSlices(long ttl, int count, Clock clock, Executor executor, ColumnFamilyOptions template) {
        checkArgument(count >= 2 && count <= 24, "kv.dedup.time-slices must be between 2 and 24");
        checkArgument(ttl > 0, "Time slices require a positive deduplication TTL");
        this.ttl = ttl;
        this.width = 1 + (ttl - 1) / count;
        this.clock = clock;
        this.executor = executor;
        // Copy before the legacy CF receives its per-key TTL filter. Share native cache and
        // write buffer resources, but never let a size-based FIFO policy evict live markers.
        this.options =
                new ColumnFamilyOptions(template)
                        .setCompactionStyle(CompactionStyle.LEVEL)
                        .setTtl(0)
                        .setPeriodicCompactionSeconds(0);
    }

    RocksDB open(
            File path,
            DBOptions dbOptions,
            ColumnFamilyOptions defaults,
            List<ColumnFamilyHandle> handles,
            ResourceGuard resourceGuard)
            throws IOException, RocksDBException {
        guard = resourceGuard;
        List<ColumnFamilyDescriptor> descriptors = new ArrayList<>();
        descriptors.add(new ColumnFamilyDescriptor(RocksDB.DEFAULT_COLUMN_FAMILY, defaults));
        List<Long> ends = new ArrayList<>();
        if (new File(path, "CURRENT").exists()) {
            try (Options listing = new Options()) {
                for (byte[] name : RocksDB.listColumnFamilies(listing, path.getAbsolutePath())) {
                    if (Arrays.equals(name, RocksDB.DEFAULT_COLUMN_FAMILY)) {
                        continue;
                    }
                    String id = new String(name, StandardCharsets.UTF_8);
                    if (!id.startsWith(PREFIX)) {
                        throw new IOException("Unexpected deduplication column family: " + id);
                    }
                    ends.add(Long.parseLong(id.substring(PREFIX.length())));
                    descriptors.add(new ColumnFamilyDescriptor(name, options));
                }
            }
        }
        db =
                RocksDBOperationUtils.openDB(
                        path.getAbsolutePath(), descriptors, handles, dbOptions, false);
        try {
            // Older checkpoints may contain markers in the default CF. It remains read-only
            // with its original compaction filter; never treat an unscanned legacy CF as empty.
            try (RocksIterator it = db.newIterator(handles.get(0))) {
                it.seekToFirst();
                it.status();
                legacy = it.isValid();
            }
            for (int i = 0; i < ends.size(); i++) {
                slices.add(new Slice(ends.get(i), handles.get(i + 1)));
            }
            slices.sort((a, b) -> Long.compare(b.end, a.end));
            return db;
        } catch (Throwable failure) {
            IOUtils.closeAllQuietly(handles);
            IOUtils.closeQuietly(db);
            throw failure;
        }
    }

    // Called while constructing a native WriteBatch, including during WAL recovery. A
    // delayed flush into a sealed slice needs another pass after the write lands.
    ColumnFamilyHandle destination(byte[] marker) throws RocksDBException {
        long ts = KvValueLayout.TAGGED.readValueTag(MemorySegment.wrap(marker));
        long end = ts - ts % width;
        end = end > Long.MAX_VALUE - width ? Long.MAX_VALUE : end + width;
        for (int i = 0; i < slices.size(); i++) {
            Slice s = slices.get(i);
            if (s.end == end) {
                if (s.frozen) {
                    synchronized (this) {
                        s.frozen = false;
                        nextCheck = Long.MIN_VALUE;
                    }
                }
                return s.handle;
            }
        }
        return create(end);
    }

    private synchronized ColumnFamilyHandle create(long end) throws RocksDBException {
        byte[] name = (PREFIX + end).getBytes(StandardCharsets.UTF_8);
        Slice s = new Slice(end, db.createColumnFamily(new ColumnFamilyDescriptor(name, options)));
        int pos = 0;
        while (pos < slices.size() && slices.get(pos).end > end) {
            pos++;
        }
        slices.add(pos, s);
        nextCheck = Long.MIN_VALUE;
        return s.handle;
    }

    boolean contains(byte[] key) throws RocksDBException {
        for (int i = 0; i < slices.size(); i++) {
            Slice s = slices.get(i);
            if (db.get(s.handle, key, ArrayUtils.EMPTY_BYTE_ARRAY) != RocksDB.NOT_FOUND) {
                return true;
            }
        }
        return legacy && db.get(key, ArrayUtils.EMPTY_BYTE_ARRAY) != RocksDB.NOT_FOUND;
    }

    // Only rotate between batches. A prepared write batch may still refer to a handle.
    void beforeAppend() throws RocksDBException {
        long now = clock.milliseconds();
        if (now >= nextCheck) {
            rotate(now);
        }
    }

    private synchronized void rotate(long now) throws RocksDBException {
        nextCheck = Long.MAX_VALUE;
        for (int i = slices.size() - 1; i >= 0; i--) {
            Slice s = slices.get(i);
            if (now >= ttl && s.end <= now - ttl) {
                // A queued task checks cancellation under this monitor before using the handle.
                // Wait for an active native call to finish before destroying its handle.
                s.cancelled = true;
                if (s.compacting) {
                    nextCheck = Long.MIN_VALUE;
                    continue;
                }
                nextCheck = Long.MIN_VALUE;
                db.dropColumnFamily(s.handle);
                db.destroyColumnFamilyHandle(s.handle);
                slices.remove(i);
                continue;
            }
            if (s.end > now) {
                nextCheck = Math.min(nextCheck, s.end);
                continue;
            }
            if (s.end <= Long.MAX_VALUE - ttl) {
                nextCheck = Math.min(nextCheck, s.end + ttl);
            }
            if (!s.frozen && !s.pending) {
                s.frozen = true;
                s.pending = true;
                try {
                    executor.execute(() -> seal(s));
                } catch (RejectedExecutionException rejected) {
                    s.pending = false;
                    s.frozen = false;
                    // Avoid retrying on every append while a server is recovering many buckets.
                    nextCheck = Math.min(nextCheck, now + 30000L);
                    LOG.debug("Deferring deduplication slice compaction", rejected);
                }
            }
        }
    }

    private void seal(Slice s) {
        try (ResourceGuard.Lease ignored = guard.acquireResource()) {
            synchronized (this) {
                if (s.cancelled || !s.frozen) {
                    return;
                }
                s.compacting = true;
            }
            // Native flush and compaction keep the same CF visible to readers and checkpoints.
            // No key is copied through Java and no additional filter needs to be recovered.
            try (FlushOptions flush = new FlushOptions().setWaitForFlush(true)) {
                db.flush(flush, s.handle);
            }
            int bottom = options.numLevels() - 1;
            for (LevelMetaData level : db.getColumnFamilyMetaData(s.handle).levels()) {
                if (level.level() != bottom && !level.files().isEmpty()) {
                    try (CompactRangeOptions range =
                            new CompactRangeOptions()
                                    .setExclusiveManualCompaction(false)
                                    .setChangeLevel(true)
                                    .setTargetLevel(bottom)
                                    .setBottommostLevelCompaction(
                                            CompactRangeOptions.BottommostLevelCompaction.kSkip)) {
                        db.compactRange(s.handle, null, null, range);
                    }
                    break;
                }
            }
            db.setOptions(
                    s.handle,
                    MutableColumnFamilyOptions.builder().setDisableAutoCompactions(true).build());
        } catch (IOException | RocksDBException | RuntimeException failure) {
            if (!guard.isClosed()) {
                LOG.warn(
                        "Failed to compact deduplication slice {}; continuing with native lookups",
                        s.end,
                        failure);
            }
        } finally {
            synchronized (this) {
                s.pending = false;
                s.compacting = false;
                if (s.cancelled || !s.frozen) {
                    nextCheck = Long.MIN_VALUE;
                }
            }
        }
    }

    synchronized long property(String name, long defaultValue, boolean maximum)
            throws RocksDBException {
        long total = defaultValue;
        for (Slice s : slices) {
            // num-files-at-level0 is a string-only property in RocksDB.
            long value = Long.parseLong(db.getProperty(s.handle, name));
            total = maximum ? Math.max(total, value) : total + value;
        }
        return total;
    }

    @Override
    public synchronized void close() {
        for (Slice s : slices) {
            s.cancelled = true;
            IOUtils.closeQuietly(s.handle);
        }
        slices.clear();
        IOUtils.closeQuietly(options);
    }

    private static final class Slice {
        private final long end;
        private final ColumnFamilyHandle handle;
        private boolean cancelled;
        private boolean pending;
        private boolean compacting;
        private boolean frozen;

        private Slice(long end, ColumnFamilyHandle handle) {
            this.end = end;
            this.handle = handle;
        }
    }
}
