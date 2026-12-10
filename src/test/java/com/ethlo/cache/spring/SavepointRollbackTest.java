package com.ethlo.cache.spring;

/*-
 * #%L
 * spring-tx-cache-decorator
 * %%
 * Copyright (C) 2018 - 2026 Morten Haraldsen (ethlo)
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

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;

/**
 * PROPAGATION_NESTED and programmatic savepoints: a rollback to a savepoint discards the cache changes made after it
 */
class SavepointRollbackTest
{
    private ConcurrentMap<Object, Object> realCache;
    private Cache decorator;
    private Cache otherDecorator;
    private ConcurrentMap<Object, Object> otherRealCache;

    @BeforeEach
    void setup()
    {
        EnhancedTransactionAwareCacheDecorator.reset();
        realCache = new ConcurrentHashMap<>();
        decorator = new EnhancedTransactionAwareCacheDecorator(new ConcurrentMapCache("my-cache", realCache, true));
        otherRealCache = new ConcurrentHashMap<>();
        otherDecorator = new EnhancedTransactionAwareCacheDecorator(new ConcurrentMapCache("other", otherRealCache, true));
    }

    @AfterEach
    void cleanup()
    {
        EnhancedTransactionAwareCacheDecorator.reset();
    }

    private static Object value(final Cache cache, final Object key)
    {
        final Cache.ValueWrapper wrapper = cache.get(key);
        return wrapper != null ? wrapper.get() : null;
    }

    @Test
    void nestedRollbackDiscardsNestedPut()
    {
        Tx.commit(() ->
        {
            decorator.put("outer", "o");
            Tx.nested(nested ->
            {
                decorator.put("inner", "i");
                assertThat(value(decorator, "inner")).isEqualTo("i");
                nested.setRollbackOnly();
            });
            assertThat(decorator.get("inner")).isNull();
            assertThat(value(decorator, "outer")).isEqualTo("o");
        });

        assertThat(realCache).containsOnlyKeys("outer");
    }

    @Test
    void nestedCommitKeepsNestedPut()
    {
        Tx.commit(() ->
        {
            decorator.put("outer", "o");
            Tx.nested(nested -> decorator.put("inner", "i"));
            assertThat(value(decorator, "inner")).isEqualTo("i");
        });

        assertThat(realCache).containsEntry("outer", "o").containsEntry("inner", "i");
    }

    @Test
    void nestedRollbackRestoresOverwrittenValue()
    {
        Tx.commit(() ->
        {
            decorator.put("k", "outer");
            Tx.nested(nested ->
            {
                decorator.put("k", "first");
                decorator.put("k", "second");
                nested.setRollbackOnly();
            });
            assertThat(value(decorator, "k")).isEqualTo("outer");
        });

        assertThat(realCache).containsEntry("k", "outer");
    }

    @Test
    void nestedRollbackUndoesEvict()
    {
        realCache.put("k", "committed");

        Tx.commit(() -> Tx.nested(nested ->
        {
            decorator.evict("k");
            assertThat(decorator.get("k")).isNull();
            nested.setRollbackOnly();
        }));

        assertThat(realCache).containsEntry("k", "committed");
    }

    @Test
    void nestedRollbackUndoesClear()
    {
        realCache.put("committed", "c");

        Tx.commit(() ->
        {
            decorator.put("k", "outer");
            Tx.nested(nested ->
            {
                decorator.put("k", "inner");
                decorator.clear();
                decorator.put("x", "inner");
                assertThat(decorator.get("committed")).isNull();
                nested.setRollbackOnly();
            });
            assertThat(value(decorator, "k")).isEqualTo("outer");
            assertThat(decorator.get("x")).isNull();
            assertThat(value(decorator, "committed")).isEqualTo("c");
        });

        assertThat(realCache).containsEntry("committed", "c").containsEntry("k", "outer").doesNotContainKey("x");
    }

    @Test
    void nestedRollbackKeepsClearMadeBeforeSavepoint()
    {
        realCache.put("committed", "c");

        Tx.commit(() ->
        {
            decorator.clear();
            Tx.nested(nested ->
            {
                decorator.put("x", "inner");
                nested.setRollbackOnly();
            });
            assertThat(decorator.get("committed")).isNull();
        });

        assertThat(realCache).isEmpty();
    }

    @Test
    void nestedRollbackWhenOuterHadNotTouchedCache()
    {
        Tx.commit(() ->
        {
            Tx.nested(nested ->
            {
                decorator.put("inner", "i");
                nested.setRollbackOnly();
            });
            assertThat(decorator.get("inner")).isNull();
            decorator.put("after", "a");
        });

        assertThat(realCache).containsOnlyKeys("after");
    }

    @Test
    void nestedRollbackCoversAllCaches()
    {
        Tx.commit(() ->
        {
            decorator.put("outer", "o");
            Tx.nested(nested ->
            {
                decorator.put("inner", "i");
                otherDecorator.put("inner", "i");
                nested.setRollbackOnly();
            });
        });

        assertThat(realCache).containsOnlyKeys("outer");
        assertThat(otherRealCache).isEmpty();
    }

    @Test
    void innerNestedRollbackKeepsMiddleChanges()
    {
        Tx.commit(() ->
        {
            decorator.put("a", 1);
            Tx.nested(middle ->
            {
                decorator.put("b", 2);
                Tx.nested(inner ->
                {
                    decorator.put("c", 3);
                    decorator.put("b", 20);
                    inner.setRollbackOnly();
                });
                assertThat(value(decorator, "b")).isEqualTo(2);
            });
        });

        assertThat(realCache).containsEntry("a", 1).containsEntry("b", 2).doesNotContainKey("c");
    }

    @Test
    void middleNestedRollbackDiscardsCommittedInnerChanges()
    {
        Tx.commit(() ->
        {
            decorator.put("a", 1);
            Tx.nested(middle ->
            {
                decorator.put("b", 2);
                Tx.nested(inner -> decorator.put("c", 3));
                middle.setRollbackOnly();
            });
        });

        assertThat(realCache).containsOnlyKeys("a");
    }

    @Test
    void rollbackAfterManyNestedCommits()
    {
        Tx.commit(() ->
        {
            for (int i = 0; i < 100; i++)
            {
                final int n = i;
                Tx.nested(nested -> decorator.put(n, n));
            }
            Tx.nested(nested ->
            {
                decorator.put(5, "changed");
                decorator.evict(6);
                nested.setRollbackOnly();
            });
        });

        assertThat(realCache).hasSize(100).containsEntry(5, 5).containsEntry(6, 6);
    }

    @Test
    void programmaticSavepointCanBeRolledBackToTwice()
    {
        Tx.required(status ->
        {
            decorator.put("before", "b");
            final Object savepoint = status.createSavepoint();

            decorator.put("first", 1);
            status.rollbackToSavepoint(savepoint);
            assertThat(decorator.get("first")).isNull();

            decorator.put("second", 2);
            status.rollbackToSavepoint(savepoint);
            assertThat(decorator.get("second")).isNull();

            decorator.put("third", 3);
            status.releaseSavepoint(savepoint);
        });

        assertThat(realCache).containsOnlyKeys("before", "third");
    }

    @Test
    void rollbackToEarlierProgrammaticSavepointDiscardsLaterOnes()
    {
        Tx.required(status ->
        {
            final Object first = status.createSavepoint();
            decorator.put("a", 1);
            final Object second = status.createSavepoint();
            decorator.put("b", 2);
            status.rollbackToSavepoint(first);
            decorator.put("c", 3);
            // A rollback to the dropped second savepoint is not possible in a real resource; the first stays usable
            status.rollbackToSavepoint(first);
            assertThat(second).isNotNull();
        });

        assertThat(realCache).isEmpty();
    }

    @Test
    void cacheDelegateReadsAfterNestedRollbackRereadsDelegate()
    {
        final Cache reading = EnhancedTransactionAwareCacheDecorator.builder(new ConcurrentMapCache("reading", realCache, true))
                .cacheDelegateReads(true)
                .build();

        Tx.commit(() ->
        {
            Tx.nested(nested ->
            {
                assertThat(reading.get("k")).isNull();
                nested.setRollbackOnly();
            });
            realCache.put("k", "now");
            assertThat(value(reading, "k")).isEqualTo("now");
        });
    }
}
