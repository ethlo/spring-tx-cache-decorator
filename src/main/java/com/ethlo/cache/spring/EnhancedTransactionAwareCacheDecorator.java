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

import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.support.SimpleValueWrapper;
import org.springframework.lang.NonNull;
import org.springframework.lang.Nullable;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.Assert;

/**
 * Cache decorator that keeps changes made inside a Spring-managed transaction visible within that transaction, and
 * copies them to the delegate cache only after commit. Outside a transaction, all operations go straight to the
 * delegate cache.
 * <p>
 * The asynchronous {@code retrieve} methods are not transaction-aware and always read from the delegate cache.
 *
 * @see #builder(Cache)
 * @see EnhancedTransactionAwareCacheManager
 */
public class EnhancedTransactionAwareCacheDecorator implements Cache
{
    private static final Logger logger = LoggerFactory.getLogger(EnhancedTransactionAwareCacheDecorator.class);

    /**
     * State of the synchronization scope that is current on this thread, or null if it has not touched a cache.
     * Each scope (transaction, or suspended/non-transactional scope) gets its own state. A suspended scope's state
     * is held by its {@link CacheSynchronization} and restored on resume.
     */
    private static final ThreadLocal<TransactionCacheState> transientData = new ThreadLocal<>();

    /**
     * Remembers, with cacheDelegateReads, that the delegate had no entry. Read-only, so never copied to the delegate.
     */
    private static final ReadOnlyValueWrapper MISS = new ReadOnlyValueWrapper(null);

    private final Cache targetCache;
    private final boolean cacheDelegateReads;

    /**
     * Decorate a cache with default settings
     *
     * @param targetCache The cache to delegate to
     */
    public EnhancedTransactionAwareCacheDecorator(final Cache targetCache)
    {
        this(builder(targetCache));
    }

    private EnhancedTransactionAwareCacheDecorator(final Builder builder)
    {
        this.targetCache = builder.targetCache;
        this.cacheDelegateReads = builder.cacheDelegateReads;
    }

    /**
     * @param targetCache The cache to delegate to
     * @return A builder for a decorator of the given cache
     */
    public static Builder builder(final Cache targetCache)
    {
        return new Builder(targetCache);
    }

    /**
     * @return The cache this decorator delegates to
     */
    public Cache getTargetCache()
    {
        return targetCache;
    }

    @Override
    @NonNull
    public String getName()
    {
        return targetCache.getName();
    }

    @Override
    @NonNull
    public Object getNativeCache()
    {
        return targetCache.getNativeCache();
    }

    /**
     * Removes any transient data of the current scope without copying it to the delegate caches. For tests.
     */
    static void reset()
    {
        transientData.remove();
    }

    /**
     * Get the state of the current synchronization scope, creating it and registering its synchronization if needed.
     * Only call when synchronization is active.
     */
    private static TransactionCacheState currentStateForWrite()
    {
        TransactionCacheState state = transientData.get();
        if (state == null)
        {
            state = new TransactionCacheState();
            TransactionSynchronizationManager.registerSynchronization(new CacheSynchronization(state));
            transientData.set(state);
            logger.debug("Transaction synchronization callback added");
        }
        return state;
    }

    /**
     * @return Whether cache operations should be held transiently: synchronization is active and the current scope's
     * changes have not already been copied to the delegate caches
     */
    private static boolean isTransactionalScope()
    {
        if (!TransactionSynchronizationManager.isSynchronizationActive())
        {
            return false;
        }
        final TransactionCacheState state = transientData.get();
        return state == null || !state.isCompleting();
    }

    /**
     * Copy transient changes to the delegate caches. Clears and evictions are applied before puts, and a failure on
     * one entry is logged without stopping the others, so a failing delegate cannot leave stale entries behind
     * because a later eviction was skipped.
     */
    private static void copyTransientToDelegateCaches(final TransactionCacheState state)
    {
        for (final TransientCacheData tcd : state.all())
        {
            final Cache cache = tcd.getDelegate();
            if (tcd.isCleared())
            {
                apply(() -> cache.clear(), "clearing delegate cache {}", cache.getName());
            }

            for (Map.Entry<Object, ValueWrapper> entry : tcd.getTransientCache().entrySet())
            {
                if (entry.getValue() == EvictMarker.INSTANCE)
                {
                    final Object key = entry.getKey();
                    logger.debug("Evicting {} from delegate cache {}", key, cache.getName());
                    apply(() -> cache.evict(key), "evicting {} from delegate cache {}", key, cache.getName());
                }
            }
        }

        for (final TransientCacheData tcd : state.all())
        {
            final Cache cache = tcd.getDelegate();
            for (Map.Entry<Object, ValueWrapper> entry : tcd.getTransientCache().entrySet())
            {
                final ValueWrapper valueWrapper = entry.getValue();
                if (valueWrapper != EvictMarker.INSTANCE && !(valueWrapper instanceof ReadOnlyValueWrapper))
                {
                    final Object key = entry.getKey();
                    final Object value = valueWrapper.get();
                    logger.debug("Setting {}={} in delegate cache {}", key, value, cache.getName());
                    apply(() -> cache.put(key, value), "setting {} in delegate cache {}", key, cache.getName());
                }
            }
        }

        // Everything is applied; a later flush of the same state must not repeat a clear
        state.clear();
    }

    private static void apply(final Runnable operation, final String description, final Object... args)
    {
        try
        {
            operation.run();
        }
        catch (RuntimeException exc)
        {
            final Object[] logArgs = Arrays.copyOf(args, args.length + 1);
            logArgs[args.length] = exc;
            logger.warn("Failed " + description + " after commit", logArgs);
        }
    }

    /**
     * @return Whether the current synchronization scope on this thread holds changes not yet copied to the delegate
     * caches. For tests.
     */
    static boolean isDirty()
    {
        final TransactionCacheState state = transientData.get();
        return state != null && state.all().stream().anyMatch(TransientCacheData::isDirty);
    }

    @Override
    @Nullable
    public ValueWrapper get(@NonNull final Object key)
    {
        if (!isTransactionalScope())
        {
            return targetCache.get(key);
        }

        final TransientCacheData existing = existingTcd();
        if (existing != null)
        {
            final ValueWrapper res = existing.get(key);
            if (res == EvictMarker.INSTANCE || res == MISS)
            {
                // Explicitly evicted in this transaction, or known to be missing from the delegate
                return null;
            }
            else if (res != null)
            {
                return res;
            }
            else if (existing.isCleared())
            {
                return null;
            }
        }

        logger.debug("Fetching {} from delegate cache {}", key, targetCache.getName());
        final ValueWrapper fromRealCache = targetCache.get(key);

        if (!cacheDelegateReads)
        {
            return fromRealCache;
        }

        // Avoid the delegate cache being utilized again for this transaction. A miss stays a miss; a cached null
        // (from a delegate allowing null values) stays a cached null.
        final ValueWrapper result = fromRealCache != null ? new ReadOnlyValueWrapper(fromRealCache.get()) : MISS;
        tcdForWrite().put(key, result);
        return fromRealCache != null ? result : null;
    }

    /**
     * @return The transient data for this cache in the current scope, or null if this scope has not touched it
     */
    @Nullable
    private TransientCacheData existingTcd()
    {
        final TransactionCacheState state = transientData.get();
        return state != null ? state.find(targetCache) : null;
    }

    private TransientCacheData tcdForWrite()
    {
        logger.trace("Getting transient cache for {}", targetCache.getName());
        return currentStateForWrite().get(targetCache);
    }

    @Override
    @Nullable
    public <T> T get(final @NonNull Object key, final Class<T> type)
    {
        final ValueWrapper wrapper = get(key);
        final Object value = wrapper != null ? wrapper.get() : null;
        if (value != null && type != null && !type.isInstance(value))
        {
            throw new IllegalStateException("Cached value is not of required type [" + type.getName() + "]: " + value);
        }
        return (T) value;
    }

    @Override
    @Nullable
    public <T> T get(final @NonNull Object key, final @NonNull Callable<T> valueLoader)
    {
        if (!isTransactionalScope())
        {
            return targetCache.get(key, valueLoader);
        }
        final ValueWrapper res = get(key);
        if (res != null)
        {
            return (T) res.get();
        }

        final T storedData = (T) new LoadFunction(valueLoader).apply(key);
        tcdForWrite().put(key, new SimpleValueWrapper(storedData));
        return storedData;
    }

    @Override
    public void put(final @NonNull Object key, final Object value)
    {
        if (!isTransactionalScope())
        {
            targetCache.put(key, value);
            return;
        }
        tcdForWrite().put(key, new SimpleValueWrapper(value));
    }

    /**
     * Inside a transaction, the check and the put are made against the transaction's view: an absent key is put
     * transiently and copied to the delegate cache on commit. The delegate cache is not locked, so another
     * transaction may put the same key in the meantime; its value is then overwritten on commit.
     */
    @Override
    @Nullable
    public ValueWrapper putIfAbsent(final @NonNull Object key, final Object value)
    {
        if (!isTransactionalScope())
        {
            return targetCache.putIfAbsent(key, value);
        }
        final ValueWrapper existing = get(key);
        if (existing != null)
        {
            return existing;
        }
        put(key, value);
        return null;
    }

    @Override
    @Nullable
    public CompletableFuture<?> retrieve(final @NonNull Object key)
    {
        return targetCache.retrieve(key);
    }

    @Override
    @NonNull
    public <T> CompletableFuture<T> retrieve(final @NonNull Object key, final @NonNull Supplier<CompletableFuture<T>> valueLoader)
    {
        return targetCache.retrieve(key, valueLoader);
    }

    /**
     * Inside a transaction, the eviction is visible immediately within the transaction and applied to the delegate
     * cache on commit, like {@link #evict(Object)}.
     *
     * @return Whether the key was present, as seen by the current transaction
     */
    @Override
    public boolean evictIfPresent(final @NonNull Object key)
    {
        if (!isTransactionalScope())
        {
            return targetCache.evictIfPresent(key);
        }
        final boolean present = get(key) != null;
        evict(key);
        return present;
    }

    /**
     * Inside a transaction, the invalidation is visible immediately within the transaction and applied to the
     * delegate cache on commit, like {@link #clear()}.
     *
     * @return Outside a transaction, the delegate's result. Inside a transaction, false, as prior presence of
     * entries is not determined.
     */
    @Override
    public boolean invalidate()
    {
        if (!isTransactionalScope())
        {
            return targetCache.invalidate();
        }
        clear();
        return false;
    }

    @Override
    public void evict(final @NonNull Object key)
    {
        if (!isTransactionalScope())
        {
            targetCache.evict(key);
            return;
        }
        tcdForWrite().put(key, EvictMarker.INSTANCE);
    }

    @Override
    public void clear()
    {
        if (!isTransactionalScope())
        {
            targetCache.clear();
            return;
        }
        tcdForWrite().clear();
    }

    /**
     * Copies one scope's transient changes to the delegate caches on commit. Changes made after a savepoint are
     * discarded when the transaction rolls back to it (for example a PROPAGATION_NESTED transaction rolling back). While its transaction is suspended
     * (for example by REQUIRES_NEW or NOT_SUPPORTED), its state is taken off the thread so the inner scope starts
     * with its own, and it is put back on resume.
     */
    private static final class CacheSynchronization implements TransactionSynchronization
    {
        private final TransactionCacheState state;

        private CacheSynchronization(final TransactionCacheState state)
        {
            this.state = state;
        }

        @Override
        public void suspend()
        {
            transientData.remove();
            logger.debug("Transaction suspended. Parked transient data");
        }

        @Override
        public void resume()
        {
            transientData.set(state);
            logger.debug("Transaction resumed. Restored transient data");
        }

        @Override
        public void savepoint(final Object savepoint)
        {
            state.savepoint(savepoint);
        }

        @Override
        public void savepointRollback(final Object savepoint)
        {
            logger.debug("Rollback to savepoint. Discarding transient data changed after it");
            state.rollbackTo(savepoint);
        }

        @Override
        public void afterCommit()
        {
            logger.debug("Transaction commit. Copying to delegate cache");
            // Cache operations from afterCommit callbacks that run after this one go straight to the delegate caches
            state.setCompleting();
            copyTransientToDelegateCaches(state);
        }

        @Override
        public void afterCompletion(final int status)
        {
            try
            {
                if (status == STATUS_COMMITTED)
                {
                    // Changes made by afterCommit callbacks of other synchronizations in a scope whose own
                    // afterCommit was not invoked (registered while afterCommit callbacks were running)
                    copyTransientToDelegateCaches(state);
                }
            }
            finally
            {
                if (transientData.get() == state)
                {
                    transientData.remove();
                }
                logger.debug("Transaction completed. Cleared transient data");
            }
        }
    }

    /**
     * Builder for {@link EnhancedTransactionAwareCacheDecorator}
     */
    public static final class Builder
    {
        private final Cache targetCache;
        private boolean cacheDelegateReads = false;

        private Builder(final Cache targetCache)
        {
            Assert.notNull(targetCache, "targetCache must not be null");
            this.targetCache = targetCache;
        }

        /**
         * Whether to keep values read from the delegate cache (including misses) for the rest of the transaction,
         * avoiding repeated round-trips to a remote delegate. Values read this way are not written back. Default
         * false.
         * <p>
         * When enabled, changes committed by other transactions are not seen for keys this transaction already read.
         *
         * @param cacheDelegateReads Whether to keep delegate reads
         * @return This builder
         */
        public Builder cacheDelegateReads(final boolean cacheDelegateReads)
        {
            this.cacheDelegateReads = cacheDelegateReads;
            return this;
        }

        /**
         * @return The decorator
         */
        public EnhancedTransactionAwareCacheDecorator build()
        {
            return new EnhancedTransactionAwareCacheDecorator(this);
        }
    }

    private static class LoadFunction implements Function<Object, Object>
    {
        private final Callable<?> valueLoader;

        private LoadFunction(Callable<?> valueLoader)
        {
            this.valueLoader = valueLoader;
        }

        @Override
        public Object apply(Object o)
        {
            try
            {
                return this.valueLoader.call();
            }
            catch (Exception ex)
            {
                throw new ValueRetrievalException(o, this.valueLoader, ex);
            }
        }
    }
}
