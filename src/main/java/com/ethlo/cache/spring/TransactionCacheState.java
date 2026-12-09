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

import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.cache.Cache;

/**
 * Transient cache changes belonging to one transaction synchronization scope on the current thread.
 */
public class TransactionCacheState
{
    // Keyed by delegate instance, so different caches that share a name are kept apart
    private final Map<Cache, TransientCacheData> transientCaches = new IdentityHashMap<>();

    private boolean hasSyncSetup = false;

    private boolean completing = false;

    boolean isCompleting()
    {
        return completing;
    }

    void setCompleting()
    {
        this.completing = true;
    }

    /**
     * @deprecated Internal; a state now always has its synchronization registered when it is created
     */
    @Deprecated
    public boolean isSyncSetup()
    {
        return hasSyncSetup;
    }

    /**
     * @deprecated Internal
     */
    @Deprecated
    public void setupCacheSynchronizationCallback()
    {
        this.hasSyncSetup = true;
    }

    public TransientCacheData get(final Cache cache)
    {
        return transientCaches.computeIfAbsent(cache, TransientCacheData::new);
    }

    TransientCacheData find(final Cache cache)
    {
        return transientCaches.get(cache);
    }

    void clear()
    {
        transientCaches.clear();
    }

    Collection<TransientCacheData> all()
    {
        return transientCaches.values();
    }

    /**
     * @return A snapshot keyed by cache name. If several caches share a name, only one of them is included.
     * @deprecated Internal; use is discouraged as cache names are not unique
     */
    @Deprecated
    public Map<String, TransientCacheData> transientCaches()
    {
        final Map<String, TransientCacheData> byName = new LinkedHashMap<>();
        transientCaches.forEach((cache, data) -> byName.putIfAbsent(cache.getName(), data));
        return byName;
    }
}
