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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Regression tests for known defects (ids refer to the December 2026 code review).
 * <p>
 * Each test describes the correct behaviour and currently fails, so it is {@link Disabled} with the finding id.
 * The pull request that fixes a finding removes the corresponding {@code @Disabled}.
 * Run them all with {@code -Djunit.jupiter.conditions.deactivate=org.junit.*DisabledCondition}.
 */
class KnownDefectsTest
{
    private ConcurrentMap<Object, Object> realCache;
    private Cache decorator;

    @BeforeEach
    void setup()
    {
        EnhancedTransactionAwareCacheDecorator.reset();
        realCache = new ConcurrentHashMap<>();
        decorator = new EnhancedTransactionAwareCacheDecorator(new ConcurrentMapCache("my-cache", realCache, true));
    }

    @AfterEach
    void cleanup()
    {
        EnhancedTransactionAwareCacheDecorator.reset();
    }

    // H1: nested and suspended transactions share one state

    @Test
    @Disabled("H1: writes from a rolled-back REQUIRES_NEW are published when the outer transaction commits")
    void requiresNewRollbackIsNotPublishedByOuterCommit()
    {
        Tx.commit(() ->
        {
            decorator.put("outer", "o");
            Tx.requiresNew(inner ->
            {
                decorator.put("inner", "i");
                inner.setRollbackOnly();
            });
            assertThat(decorator.get("inner")).isNull();
        });

        assertThat(realCache).containsOnlyKeys("outer");
    }

    @Test
    @Disabled("H1: a REQUIRES_NEW commit is only applied when (and if) the outer transaction commits")
    void requiresNewCommitIsAppliedWhenItCommits()
    {
        realCache.put("k", "stale");

        Tx.rollback(() ->
        {
            decorator.put("outer", "o");
            Tx.requiresNew(inner ->
            {
                decorator.evict("k");
                decorator.put("inner", "i");
            });
            assertThat(realCache).doesNotContainKey("k").containsEntry("inner", "i");
        });

        assertThat(realCache).doesNotContainKeys("k", "outer").containsEntry("inner", "i");
    }

    @Test
    @Disabled("H1: the inner REQUIRES_NEW does not see uncommitted writes of the suspended outer transaction")
    void requiresNewDoesNotSeeOuterUncommittedWrites()
    {
        Tx.commit(() ->
        {
            decorator.put("k", "outer-uncommitted");
            Tx.requiresNew(inner -> assertThat(decorator.get("k")).isNull());
            assertThat(decorator.get("k", String.class)).isEqualTo("outer-uncommitted");
        });
    }

    @Test
    @Disabled("H1: a NOT_SUPPORTED scope inside a transaction parks its writes in the suspended transaction's state")
    void notSupportedScopeDoesNotJoinSuspendedTransaction()
    {
        Tx.rollback(() ->
        {
            decorator.put("outer", "o");
            Tx.notSupported(() -> decorator.put("non-tx", "n"));
        });

        assertThat(realCache).containsOnlyKeys("non-tx");
    }

    // H2: with cacheCacheResult=true, a miss becomes a cached null

    @Test
    @Disabled("H2: a repeated miss is reported as a cached null and the value loader is skipped")
    void repeatedMissStaysAMissWithCacheCacheResult()
    {
        final Cache cachingDecorator = new EnhancedTransactionAwareCacheDecorator(new ConcurrentMapCache("my-cache", realCache, true), true);
        final AtomicInteger loads = new AtomicInteger();

        Tx.commit(() ->
        {
            assertThat(cachingDecorator.get("k")).isNull();
            assertThat(cachingDecorator.get("k")).isNull();
            assertThat(cachingDecorator.get("k", () -> "loaded-" + loads.incrementAndGet())).isEqualTo("loaded-1");
        });

        assertThat(realCache).containsEntry("k", "loaded-1");
    }

    // H3: cache writes from other afterCommit callbacks are dropped

    @Test
    @Disabled("H3: a cache write from an afterCommit callback registered after the decorator's is silently lost")
    void writeFromLaterAfterCommitCallbackReachesDelegate()
    {
        Tx.commit(() ->
        {
            decorator.put("a", 1);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization()
            {
                @Override
                public void afterCommit()
                {
                    decorator.put("fromAfterCommit", 2);
                }
            });
        });

        assertThat(realCache).containsEntry("a", 1).containsEntry("fromAfterCommit", 2);
    }

    // H4: evictIfPresent and invalidate bypass the transient layer

    @Test
    @Disabled("H4: evictIfPresent is not reflected inside the transaction and an earlier put is written back on commit")
    void evictIfPresentInsideTransactionIsHonoured()
    {
        realCache.put("k", "old");

        Tx.commit(() ->
        {
            decorator.put("k", "new");
            decorator.evictIfPresent("k");
            assertThat(decorator.get("k")).isNull();
        });

        assertThat(realCache).doesNotContainKey("k");
    }

    @Test
    @Disabled("H4: invalidate is not reflected inside the transaction and earlier puts are written back on commit")
    void invalidateInsideTransactionIsHonoured()
    {
        realCache.put("k", "old");

        Tx.commit(() ->
        {
            decorator.put("k", "new");
            decorator.invalidate();
            assertThat(decorator.get("k")).isNull();
        });

        assertThat(realCache).isEmpty();
    }

    // H5: caches with the same name share transient state

    @Test
    @Disabled("H5: two delegates with the same cache name share one transient map and flush to the first delegate")
    void sameNamedCachesAreKeptApart()
    {
        final ConcurrentMap<Object, Object> local = new ConcurrentHashMap<>();
        final ConcurrentMap<Object, Object> remote = new ConcurrentHashMap<>();
        final Cache a = new EnhancedTransactionAwareCacheDecorator(new ConcurrentMapCache("same", local, true));
        final Cache b = new EnhancedTransactionAwareCacheDecorator(new ConcurrentMapCache("same", remote, true));

        Tx.commit(() ->
        {
            a.put("x", "A");
            b.put("y", "B");
            assertThat(a.get("y")).isNull();
        });

        assertThat(local).containsOnlyKeys("x");
        assertThat(remote).containsOnlyKeys("y");
    }

    // H6: a failing delegate write during flush

    @Test
    @Disabled("H6: one failing delegate write aborts the flush (skipping evictions) and throws after the commit")
    void failingDelegateWriteDoesNotBlockOtherChangesOrFailTheCaller()
    {
        realCache.put("k", "stale");
        final Cache failingOnPut = new ConcurrentMapCache("my-cache", realCache, true)
        {
            @Override
            public void put(final Object key, final Object value)
            {
                if ("bad".equals(key))
                {
                    throw new IllegalStateException("Delegate unavailable");
                }
                super.put(key, value);
            }
        };
        final Cache decorator = new EnhancedTransactionAwareCacheDecorator(failingOnPut);

        assertThatCode(() -> Tx.commit(() ->
        {
            decorator.put("bad", 1);
            decorator.evict("k");
            decorator.put("good", 2);
        })).doesNotThrowAnyException();

        assertThat(realCache).doesNotContainKeys("k", "bad").containsEntry("good", 2);
    }

    // M1, M2: Cache contract deviations

    @Test
    @Disabled("M1: putIfAbsent throws even when no transaction is active")
    void putIfAbsentOutsideTransactionDelegates()
    {
        assertThat(decorator.putIfAbsent("k", "v")).isNull();
        assertThat(decorator.putIfAbsent("k", "other")).isNotNull().extracting(Cache.ValueWrapper::get).isEqualTo("v");
        assertThat(realCache).containsEntry("k", "v");
    }

    @Test
    @Disabled("M2: get(key, type) does not check the type inside a transaction")
    void getWithWrongTypeThrowsIllegalStateInsideTransaction()
    {
        Tx.commit(() ->
        {
            decorator.put("k", "a string");
            assertThatThrownBy(() -> decorator.get("k", Integer.class)).isInstanceOf(IllegalStateException.class);
        });
    }
}
