package com.ethlo.cache.spring;

/*-
 * #%L
 * spring-tx-cache-decorator
 * %%
 * Copyright (C) 2018 - 2019 Morten Haraldsen (ethlo)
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

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.cache.Cache;

final class TransientCacheData
{
    private final Map<Object, Cache.ValueWrapper> transientCache = new ConcurrentHashMap<>();
    private final Map<Object, Cache.ValueWrapper> readOnlyView = Collections.unmodifiableMap(transientCache);
    private final Cache delegate;
    private final TransactionCacheState owner;

    private boolean isCleared = false;

    TransientCacheData(final Cache delegate, final TransactionCacheState owner)
    {
        this.delegate = delegate;
        this.owner = owner;
    }

    boolean isCleared()
    {
        return isCleared;
    }

    Cache.ValueWrapper get(final Object key)
    {
        return transientCache.get(key);
    }

    void put(final Object key, final Cache.ValueWrapper value)
    {
        owner.beforeChange(this, key);
        transientCache.put(key, value);
    }

    /**
     * Mark the delegate cache to be cleared on commit, and forget all transient entries
     */
    void clear()
    {
        owner.beforeClear(this);
        isCleared = true;
        transientCache.clear();
    }

    /**
     * @return A read-only view of the transient entries
     */
    Map<Object, Cache.ValueWrapper> getTransientCache()
    {
        return readOnlyView;
    }

    Cache getDelegate()
    {
        return delegate;
    }

    boolean isDirty()
    {
        return transientCache.values().stream().anyMatch(valueWrapper -> (!(valueWrapper instanceof ReadOnlyValueWrapper)));
    }

    /**
     * Put back an earlier state, without journaling. For rolling back to a savepoint.
     */
    void restore(final Map<Object, Cache.ValueWrapper> entries, final boolean cleared)
    {
        transientCache.clear();
        transientCache.putAll(entries);
        isCleared = cleared;
    }

    /**
     * Put back an earlier value of one key, without journaling. A null value removes the key.
     */
    void restore(final Object key, final Cache.ValueWrapper value)
    {
        if (value == null)
        {
            transientCache.remove(key);
        }
        else
        {
            transientCache.put(key, value);
        }
    }

    void restoreCleared(final boolean cleared)
    {
        isCleared = cleared;
    }
}
