package com.ethlo.cache.spring;

/*-
 * #%L
 * spring-tx-cache-decorator
 * %%
 * Copyright (C) 2018 - 2024 Morten Haraldsen (ethlo)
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.lang.NonNull;
import org.springframework.lang.Nullable;
import org.springframework.util.Assert;

/**
 * Cache manager that decorates every cache of a target cache manager with an
 * {@link EnhancedTransactionAwareCacheDecorator}. Register it as the application's {@link CacheManager} to make
 * {@code @Cacheable}, {@code @CachePut} and {@code @CacheEvict} transaction-aware.
 */
public class EnhancedTransactionAwareCacheManager implements CacheManager
{
    private final CacheManager targetCacheManager;
    private final boolean cacheDelegateReads;
    private final ConcurrentMap<String, EnhancedTransactionAwareCacheDecorator> decorated = new ConcurrentHashMap<>();

    /**
     * @param targetCacheManager The cache manager whose caches to decorate
     */
    public EnhancedTransactionAwareCacheManager(final CacheManager targetCacheManager)
    {
        this(targetCacheManager, false);
    }

    /**
     * @param targetCacheManager The cache manager whose caches to decorate
     * @param cacheDelegateReads See {@link EnhancedTransactionAwareCacheDecorator.Builder#cacheDelegateReads(boolean)}
     */
    public EnhancedTransactionAwareCacheManager(final CacheManager targetCacheManager, final boolean cacheDelegateReads)
    {
        Assert.notNull(targetCacheManager, "targetCacheManager must not be null");
        this.targetCacheManager = targetCacheManager;
        this.cacheDelegateReads = cacheDelegateReads;
    }

    @Override
    @Nullable
    public Cache getCache(final @NonNull String name)
    {
        final Cache target = targetCacheManager.getCache(name);
        if (target == null)
        {
            return null;
        }

        // Re-decorate if the target manager replaced its cache instance
        return decorated.compute(name, (key, existing) ->
                existing != null && existing.getTargetCache() == target
                        ? existing
                        : EnhancedTransactionAwareCacheDecorator.builder(target).cacheDelegateReads(cacheDelegateReads).build());
    }

    @Override
    @NonNull
    public Collection<String> getCacheNames()
    {
        return targetCacheManager.getCacheNames();
    }

    /**
     * @return The cache manager whose caches are decorated
     */
    public CacheManager getTargetCacheManager()
    {
        return targetCacheManager;
    }
}
