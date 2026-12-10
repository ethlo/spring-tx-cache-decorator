package com.ethlo.cache.spring;

/*-
 * #%L
 * spring-tx-cache-decorator
 * %%
 * Copyright (C) 2018 - 2020 Morten Haraldsen (ethlo)
 * %%
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 * #L%
 */

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.cache.Cache;

final class TransactionCacheState
{
    // Keyed by delegate instance, so different caches that share a name are kept apart
    private final Map<Cache, TransientCacheData> transientCaches = new IdentityHashMap<>();

    /**
     * Savepoints created while this state was current, oldest first. Each journals the changes made after it, so a
     * rollback to it can undo them. Spring does not report savepoint releases, so released savepoints stay until the
     * transaction completes; their journals together hold at most one entry per change made.
     */
    private final List<SavepointJournal> savepoints = new ArrayList<>();

    private boolean completing = false;

    boolean isCompleting()
    {
        return completing;
    }

    void setCompleting()
    {
        this.completing = true;
    }

    TransientCacheData get(final Cache cache)
    {
        return transientCaches.computeIfAbsent(cache, c -> new TransientCacheData(c, this));
    }

    TransientCacheData find(final Cache cache)
    {
        return transientCaches.get(cache);
    }

    void clear()
    {
        transientCaches.clear();
        savepoints.clear();
    }

    Collection<TransientCacheData> all()
    {
        return transientCaches.values();
    }

    void savepoint(final Object savepoint)
    {
        savepoints.add(new SavepointJournal(savepoint));
    }

    /**
     * Undo the changes made after the given savepoint. The savepoint itself stays, as a programmatic savepoint can be
     * rolled back to again; savepoints created after it are dropped.
     */
    void rollbackTo(final Object savepoint)
    {
        int index = savepoints.size() - 1;
        while (index >= 0 && savepoints.get(index).savepoint != savepoint)
        {
            index--;
        }

        if (index < 0)
        {
            // Created before this state existed, so every change in it was made after the savepoint
            clear();
            return;
        }

        for (int i = savepoints.size() - 1; i >= index; i--)
        {
            savepoints.get(i).undo();
        }
        savepoints.subList(index + 1, savepoints.size()).clear();
        savepoints.set(index, new SavepointJournal(savepoint));
    }

    void beforeChange(final TransientCacheData tcd, final Object key)
    {
        if (!savepoints.isEmpty())
        {
            savepoints.get(savepoints.size() - 1).beforeChange(tcd, key);
        }
    }

    void beforeClear(final TransientCacheData tcd)
    {
        if (!savepoints.isEmpty())
        {
            savepoints.get(savepoints.size() - 1).beforeClear(tcd);
        }
    }

    /**
     * The state of each transient cache as it was when the savepoint was created, recorded on first change
     */
    private static final class SavepointJournal
    {
        private final Object savepoint;
        private final Map<TransientCacheData, Undo> undos = new IdentityHashMap<>();

        private SavepointJournal(final Object savepoint)
        {
            this.savepoint = savepoint;
        }

        private Undo undoFor(final TransientCacheData tcd)
        {
            return undos.computeIfAbsent(tcd, Undo::new);
        }

        void beforeChange(final TransientCacheData tcd, final Object key)
        {
            final Undo undo = undoFor(tcd);
            if (undo.entries == null && !undo.previousValues.containsKey(key))
            {
                undo.previousValues.put(key, tcd.get(key));
            }
        }

        void beforeClear(final TransientCacheData tcd)
        {
            final Undo undo = undoFor(tcd);
            if (undo.entries == null)
            {
                // Keep all entries as they were at the savepoint; single keys need no tracking after this
                final Map<Object, Cache.ValueWrapper> entries = new HashMap<>(tcd.getTransientCache());
                undo.previousValues.forEach((key, value) ->
                {
                    if (value == null)
                    {
                        entries.remove(key);
                    }
                    else
                    {
                        entries.put(key, value);
                    }
                });
                undo.entries = entries;
                undo.previousValues.clear();
            }
        }

        void undo()
        {
            undos.values().forEach(Undo::apply);
        }
    }

    private static final class Undo
    {
        private final TransientCacheData tcd;
        private final boolean cleared;
        private final Map<Object, Cache.ValueWrapper> previousValues = new HashMap<>();
        private Map<Object, Cache.ValueWrapper> entries;

        private Undo(final TransientCacheData tcd)
        {
            this.tcd = tcd;
            this.cleared = tcd.isCleared();
        }

        void apply()
        {
            if (entries != null)
            {
                tcd.restore(entries, cleared);
            }
            else
            {
                previousValues.forEach(tcd::restore);
                tcd.restoreCleared(cleared);
            }
        }
    }
}
