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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.cache.support.NullValue;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Behaviour of the decorator in flat (single-scope) transactions, driven through real Spring transactions.
 */
class EnhancedTransactionAwareCacheDecoratorTest
{
    private ConcurrentMap<Object, Object> realCacheA;
    private ConcurrentMap<Object, Object> realCacheB;
    private Cache decoratorA;
    private Cache decoratorB;

    @BeforeEach
    void setup()
    {
        EnhancedTransactionAwareCacheDecorator.reset();
        realCacheA = new ConcurrentHashMap<>();
        realCacheB = new ConcurrentHashMap<>();
        decoratorA = new EnhancedTransactionAwareCacheDecorator(new ConcurrentMapCache("my-cache-a", realCacheA, true));
        decoratorB = new EnhancedTransactionAwareCacheDecorator(new ConcurrentMapCache("my-cache-b", realCacheB, true));
    }

    @AfterEach
    void checkCleanupOk()
    {
        assertThat(Tx.isActive()).isFalse();
        assertThat(EnhancedTransactionAwareCacheDecorator.isDirty()).isFalse();
    }

    @Test
    void putOutsideTransactionGoesStraightToDelegate()
    {
        decoratorA.put("foo", "bar");
        assertThat(realCacheA).containsEntry("foo", "bar");
    }

    @Test
    void putNullOutsideTransactionStoresNullValue()
    {
        decoratorB.put("foo", null);
        assertThat(realCacheB.get("foo")).isEqualTo(NullValue.INSTANCE);
    }

    @Test
    void nativeCacheAndName()
    {
        assertThat(decoratorA.getNativeCache()).isSameAs(realCacheA);
        assertThat(decoratorA.getName()).isEqualTo("my-cache-a");
        assertThat(decoratorB.getName()).isEqualTo("my-cache-b");
    }

    @Test
    void putIfAbsentInsideTransactionIsTransactional()
    {
        decoratorA.put("existing", "old");

        Tx.commit(() ->
        {
            assertThat(decoratorA.putIfAbsent("foo", "bar")).isNull();
            assertThat(decoratorA.putIfAbsent("foo", "other").get()).isEqualTo("bar");
            assertThat(decoratorA.putIfAbsent("existing", "new").get()).isEqualTo("old");
            assertThat(realCacheA).doesNotContainKey("foo");
        });

        assertThat(realCacheA).containsEntry("foo", "bar").containsEntry("existing", "old");
    }

    @Test
    void putIfAbsentInsideTransactionIsDiscardedOnRollback()
    {
        Tx.rollback(() -> assertThat(decoratorA.putIfAbsent("foo", "bar")).isNull());

        assertThat(realCacheA).isEmpty();
    }

    @Test
    void putIfAbsentSeesEvictionsInsideTransaction()
    {
        decoratorA.put("foo", "old");

        Tx.commit(() ->
        {
            decoratorA.evict("foo");
            assertThat(decoratorA.putIfAbsent("foo", "new")).isNull();
        });

        assertThat(realCacheA).containsEntry("foo", "new");
    }

    @Test
    void builderRejectsNullTarget()
    {
        assertThatThrownBy(() -> EnhancedTransactionAwareCacheDecorator.builder(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void putNullInsideTransactionIsVisibleAsCachedNullAndCommitted()
    {
        Tx.commit(() ->
        {
            decoratorB.put("foo", null);

            final Cache.ValueWrapper wrapper = decoratorB.get("foo");
            assertThat(wrapper).isNotNull();
            assertThat(wrapper.get()).isNull();
            assertThat(decoratorB.get("foo", Object.class)).isNull();
            assertThat(realCacheB).doesNotContainKey("foo");
        });

        assertThat(realCacheB.get("foo")).isEqualTo(NullValue.INSTANCE);
    }

    @Test
    void putIsVisibleInsideTransactionAndDiscardedOnRollback()
    {
        Tx.rollback(() ->
        {
            decoratorA.put("foo", "bar");
            assertThat(decoratorA.get("foo", String.class)).isEqualTo("bar");
            assertThat(realCacheA).doesNotContainKey("foo");
        });

        assertThat(realCacheA).doesNotContainKey("foo");
        assertThat(decoratorA.get("foo")).isNull();
    }

    @Test
    void putIsVisibleInsideTransactionAndCopiedOnCommit()
    {
        Tx.commit(() ->
        {
            decoratorA.put("foo", "bar");
            assertThat(decoratorA.get("foo", String.class)).isEqualTo("bar");
            assertThat(realCacheA).doesNotContainKey("foo");
        });

        assertThat(realCacheA).containsEntry("foo", "bar");
    }

    @Test
    void putsToSeveralCachesAreKeptApartAndCopiedOnCommit()
    {
        Tx.commit(() ->
        {
            decoratorA.put("foo", "bar");
            decoratorB.put("foo2", "bar2");

            assertThat(decoratorA.get("foo", String.class)).isEqualTo("bar");
            assertThat(decoratorA.get("foo2")).isNull();
            assertThat(decoratorB.get("foo2", String.class)).isEqualTo("bar2");
            assertThat(decoratorB.get("foo")).isNull();
            assertThat(realCacheA).isEmpty();
            assertThat(realCacheB).isEmpty();
        });

        assertThat(realCacheA).containsOnlyKeys("foo").containsEntry("foo", "bar");
        assertThat(realCacheB).containsOnlyKeys("foo2").containsEntry("foo2", "bar2");
    }

    @Test
    void overwriteIsVisibleInsideTransactionAndDiscardedOnRollback()
    {
        decoratorA.put("foo", "bar");

        Tx.rollback(() ->
        {
            assertThat(decoratorA.get("foo", String.class)).isEqualTo("bar");
            decoratorA.put("foo", "baz");
            assertThat(decoratorA.get("foo", String.class)).isEqualTo("baz");
        });

        assertThat(realCacheA).containsEntry("foo", "bar");
    }

    @Test
    void evictIsVisibleInsideTransactionAndAppliedOnCommit()
    {
        decoratorA.put("foo", "bar");

        Tx.commit(() ->
        {
            assertThat(decoratorA.get("foo", String.class)).isEqualTo("bar");
            decoratorA.evict("foo");
            assertThat(decoratorA.get("foo")).isNull();
            assertThat(realCacheA).containsKey("foo");
        });

        assertThat(realCacheA).doesNotContainKey("foo");
    }

    @Test
    void evictIsDiscardedOnRollback()
    {
        decoratorA.put("foo", "bar");

        Tx.rollback(() -> decoratorA.evict("foo"));

        assertThat(realCacheA).containsEntry("foo", "bar");
    }

    @Test
    void evictThenPutInsideTransactionCommitsTheNewValue()
    {
        decoratorA.put("foo", "bar");

        Tx.commit(() ->
        {
            decoratorA.evict("foo");
            decoratorA.put("foo", "baz");
            assertThat(decoratorA.get("foo", String.class)).isEqualTo("baz");
        });

        assertThat(realCacheA).containsEntry("foo", "baz");
    }

    @Test
    void putThenEvictInsideTransactionCommitsTheEviction()
    {
        decoratorA.put("foo", "bar");

        Tx.commit(() ->
        {
            decoratorA.put("foo", "baz");
            decoratorA.evict("foo");
            assertThat(decoratorA.get("foo")).isNull();
        });

        assertThat(realCacheA).doesNotContainKey("foo");
    }

    @Test
    void clearIsVisibleInsideTransactionAndAppliedOnCommit()
    {
        decoratorA.put("foo", "bar");

        Tx.commit(() ->
        {
            assertThat(decoratorA.get("foo", String.class)).isEqualTo("bar");
            decoratorA.clear();
            assertThat(decoratorA.get("foo")).isNull();
            assertThat(realCacheA).containsKey("foo");
        });

        assertThat(realCacheA).isEmpty();
    }

    @Test
    void clearIsDiscardedOnRollback()
    {
        decoratorA.put("foo", "bar");

        Tx.rollback(() -> decoratorA.clear());

        assertThat(realCacheA).containsEntry("foo", "bar");
    }

    @Test
    void putsAfterClearSurviveCommit()
    {
        decoratorA.put("foo", "bar");

        Tx.commit(() ->
        {
            decoratorA.clear();
            decoratorA.put("para", "bel");
        });

        assertThat(realCacheA).containsOnlyKeys("para").containsEntry("para", "bel");
    }

    @Test
    void valueLoaderIsUsedOnlyWhenMissingAndResultIsCommitted()
    {
        decoratorA.put("foo", "bar");

        Tx.commit(() ->
        {
            assertThat(decoratorA.get("foo", () -> "fresh")).isEqualTo("bar");
            decoratorA.clear();
            assertThat(decoratorA.get("foo", () -> "fresh")).isEqualTo("fresh");
            assertThat(decoratorA.get("foo", () -> "fresher")).isEqualTo("fresh");
        });

        assertThat(realCacheA).containsEntry("foo", "fresh");
    }

    @Test
    void valueLoaderResultIsDiscardedOnRollback()
    {
        Tx.rollback(() -> assertThat(decoratorA.get("foo", () -> "fresh")).isEqualTo("fresh"));

        assertThat(realCacheA).doesNotContainKey("foo");
    }

    @Test
    void valueLoaderExceptionInsideTransactionIsWrapped()
    {
        Tx.commit(() -> assertThatThrownBy(() -> decoratorA.get("foo", () ->
        {
            throw new IOException("Oh noes");
        })).isInstanceOf(Cache.ValueRetrievalException.class).hasCauseInstanceOf(IOException.class));
    }

    @Test
    void valueLoaderExceptionOutsideTransactionIsWrapped()
    {
        assertThatThrownBy(() -> decoratorA.get("foo", () ->
        {
            throw new IOException("Oh noes");
        })).isInstanceOf(Cache.ValueRetrievalException.class);
    }

    @Test
    void cacheDelegateReadsKeepsDelegateValueForTheRestOfTheTransaction()
    {
        final Cache decorator = EnhancedTransactionAwareCacheDecorator.builder(new ConcurrentMapCache("my-cache-a", realCacheA, true)).cacheDelegateReads(true).build();
        realCacheA.put("foo", "bar");

        Tx.commit(() ->
        {
            assertThat(decorator.get("foo", String.class)).isEqualTo("bar");
            realCacheA.clear();
            assertThat(decorator.get("foo", String.class)).isEqualTo("bar");
        });

        // Values read from the delegate are not written back
        assertThat(realCacheA).isEmpty();
    }

    @Test
    void readsWithoutCacheDelegateReadsRegisterNoSynchronization()
    {
        realCacheA.put("foo", "bar");

        Tx.commit(() ->
        {
            assertThat(decoratorA.get("foo", String.class)).isEqualTo("bar");
            assertThat(decoratorA.get("missing")).isNull();
            assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
        });
    }

    @Test
    void oneSynchronizationPerTransactionRegardlessOfCacheCount()
    {
        Tx.commit(() ->
        {
            decoratorA.put("a", 1);
            decoratorB.put("b", 2);
            decoratorA.evict("c");
            assertThat(TransactionSynchronizationManager.getSynchronizations()).hasSize(1);
        });
    }

    @Test
    void cacheDelegateReadsReturnsTheSameWrapperOnRepeatedReads()
    {
        final Cache decorator = EnhancedTransactionAwareCacheDecorator.builder(new ConcurrentMapCache("my-cache-a", realCacheA, true)).cacheDelegateReads(true).build();
        realCacheA.put("foo", "bar");

        Tx.commit(() ->
        {
            final Cache.ValueWrapper first = decorator.get("foo");
            assertThat(first).isNotNull();
            assertThat(decorator.get("foo")).isSameAs(first);
        });
    }

    @Test
    void cacheDelegateReadsKeepsACachedNullFromTheDelegateAsCachedNull()
    {
        final Cache decorator = EnhancedTransactionAwareCacheDecorator.builder(new ConcurrentMapCache("my-cache-a", realCacheA, true)).cacheDelegateReads(true).build();
        realCacheA.put("foo", NullValue.INSTANCE);

        Tx.commit(() ->
        {
            for (int i = 0; i < 2; i++)
            {
                final Cache.ValueWrapper wrapper = decorator.get("foo");
                assertThat(wrapper).isNotNull();
                assertThat(wrapper.get()).isNull();
            }
            assertThat(decorator.get("foo", () -> "loaded")).isNull();
        });

        assertThat(realCacheA).containsEntry("foo", NullValue.INSTANCE);
    }

    @Test
    void getWithWrongTypeThrowsIllegalStateOutsideTransaction()
    {
        decoratorA.put("foo", "bar");
        assertThatThrownBy(() -> decoratorA.get("foo", Integer.class)).isInstanceOf(IllegalStateException.class);
        assertThat(decoratorA.get("foo", Object.class)).isEqualTo("bar");
    }

    @Test
    void evictIfPresentOutsideTransactionDelegates()
    {
        decoratorA.put("foo", "bar");
        assertThat(decoratorA.evictIfPresent("foo")).isTrue();
        assertThat(decoratorA.evictIfPresent("foo")).isFalse();
        assertThat(realCacheA).isEmpty();
    }

    @Test
    void evictIfPresentInsideTransactionReportsPresenceAndIsDiscardedOnRollback()
    {
        decoratorA.put("foo", "bar");

        Tx.rollback(() ->
        {
            assertThat(decoratorA.evictIfPresent("foo")).isTrue();
            assertThat(decoratorA.evictIfPresent("foo")).isFalse();
            assertThat(decoratorA.evictIfPresent("never")).isFalse();
            assertThat(realCacheA).containsKey("foo");
        });

        assertThat(realCacheA).containsEntry("foo", "bar");
    }

    @Test
    void invalidateOutsideTransactionDelegates()
    {
        decoratorA.put("foo", "bar");
        decoratorA.invalidate();
        assertThat(realCacheA).isEmpty();
    }

    @Test
    void invalidateInsideTransactionIsDiscardedOnRollback()
    {
        decoratorA.put("foo", "bar");

        Tx.rollback(() ->
        {
            decoratorA.invalidate();
            assertThat(decoratorA.get("foo")).isNull();
        });

        assertThat(realCacheA).containsEntry("foo", "bar");
    }

    @Test
    void writeFromAfterCommitCallbackReachesDelegateWhenTransactionHadNoCacheChanges()
    {
        Tx.commit(() -> TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization()
        {
            @Override
            public void afterCommit()
            {
                decoratorA.put("fromAfterCommit", 1);
            }
        }));

        assertThat(realCacheA).containsEntry("fromAfterCommit", 1);
    }

    @Test
    void writeFromAfterCompletionCallbackGoesStraightToDelegate()
    {
        // @TransactionalEventListener(phase = AFTER_COMMIT) listeners run in afterCompletion
        Tx.commit(() ->
        {
            decoratorA.put("a", 1);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization()
            {
                @Override
                public void afterCompletion(final int status)
                {
                    decoratorA.put("fromAfterCompletion", 2);
                    decoratorA.evict("a");
                }
            });
        });

        assertThat(realCacheA).containsOnlyKeys("fromAfterCompletion");
    }

    @Test
    void writeFromAfterCommitCallbackSeesCommittedValues()
    {
        Tx.commit(() ->
        {
            decoratorA.put("a", 1);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization()
            {
                @Override
                public void afterCommit()
                {
                    assertThat(decoratorA.get("a", Integer.class)).isEqualTo(1);
                    decoratorA.put("a", 2);
                }
            });
        });

        assertThat(realCacheA).containsEntry("a", 2);
    }

    @Test
    void withoutCacheDelegateReadsDelegateChangesAreSeenImmediately()
    {
        realCacheA.put("foo", "bar");

        Tx.commit(() ->
        {
            assertThat(decoratorA.get("foo", String.class)).isEqualTo("bar");
            realCacheA.put("foo", "changed-by-other-transaction");
            assertThat(decoratorA.get("foo", String.class)).isEqualTo("changed-by-other-transaction");
        });
    }
}
