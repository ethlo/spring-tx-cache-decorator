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

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;

class EnhancedTransactionAwareCacheManagerTest
{
    private ConcurrentMapCacheManager target;
    private EnhancedTransactionAwareCacheManager manager;

    @BeforeEach
    void setup()
    {
        EnhancedTransactionAwareCacheDecorator.reset();
        target = new ConcurrentMapCacheManager("a", "b");
        manager = new EnhancedTransactionAwareCacheManager(target);
    }

    @Test
    void decoratesCachesOfTheTargetManager()
    {
        final Cache cache = manager.getCache("a");
        assertThat(cache).isInstanceOf(EnhancedTransactionAwareCacheDecorator.class);
        assertThat(((EnhancedTransactionAwareCacheDecorator) cache).getTargetCache()).isSameAs(target.getCache("a"));
        assertThat(manager.getCache("a")).isSameAs(cache);
        assertThat(manager.getCacheNames()).containsExactlyInAnyOrder("a", "b");
        assertThat(manager.getTargetCacheManager()).isSameAs(target);
    }

    @Test
    void unknownCacheIsNull()
    {
        assertThat(manager.getCache("unknown")).isNull();
    }

    @Test
    void decoratedCachesAreTransactional()
    {
        final Cache cache = manager.getCache("a");
        Tx.rollback(() -> cache.put("foo", "bar"));
        assertThat(target.getCache("a").get("foo")).isNull();

        Tx.commit(() -> cache.put("foo", "bar"));
        assertThat(target.getCache("a").get("foo", String.class)).isEqualTo("bar");
    }

    @Test
    void redecoratesWhenTargetReplacesItsCache()
    {
        final Cache first = manager.getCache("a");
        target.setAllowNullValues(false); // ConcurrentMapCacheManager recreates its caches
        final Cache second = manager.getCache("a");
        assertThat(second).isNotSameAs(first);
        assertThat(((EnhancedTransactionAwareCacheDecorator) second).getTargetCache()).isSameAs(target.getCache("a"));
    }
}
