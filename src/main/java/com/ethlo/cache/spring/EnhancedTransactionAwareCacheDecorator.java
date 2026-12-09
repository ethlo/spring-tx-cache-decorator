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
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.support.SimpleValueWrapper;
import org.springframework.cache.transaction.TransactionAwareCacheDecorator;
import org.springframework.lang.NonNull;
import org.springframework.lang.Nullable;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Cache decorator that keeps changes made inside a Spring-managed transaction visible within that transaction, and
 * copies them to the delegate cache only after commit.
 * <p>
 * The asynchronous {@code retrieve} methods are not transaction-aware and always read from the delegate cache.
 */
public class EnhancedTransactionAwareCacheDecorator extends TransactionAwareCacheDecorator
{
    private static final Logger logger = LoggerFactory.getLogger(EnhancedTransactionAwareCacheDecorator.class);

    /**
     * State of the synchronization scope that is current on this thread, or null if it has not touched a cache.
     * Each scope (transaction, or suspended/non-transactional scope) gets its own state. A suspended scope's state
     * is held by its {@link CacheSynchronization} and restored on resume.
     */
    private static final ThreadLocal<TransactionCacheState> transientData = new ThreadLocal<>();

    /**
     * Remembers, with cacheCacheResult, that the delegate had no entry. Read-only, so never copied to the delegate.
     */
    private static final ReadOnlyValueWrapper MISS = new ReadOnlyValueWrapper(null);

    private final boolean errorOnUnsafe;
    private final boolean cacheCacheResult;

    public EnhancedTransactionAwareCacheDecorator(final Cache cache)
    {
        this(cache, true, false);
    }

    /**
     * @param cache            The cache to delegate to
     * @param cacheCacheResult Whether to cache the result from the delegate cache result until the end of the transaction
     */
    public EnhancedTransactionAwareCacheDecorator(final Cache cache, final boolean cacheCacheResult)
    {
        this(cache, true, cacheCacheResult);
    }

    public EnhancedTransactionAwareCacheDecorator(final Cache cache, final boolean errorOnUnsafe, final boolean cacheCacheResult)
    {
        super(cache);
        this.errorOnUnsafe = errorOnUnsafe;
        this.cacheCacheResult = cacheCacheResult;
    }

    /**
     * Removes any transient data without any attempt to synchronize to delegate cache(s)
     */
    public static void reset()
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
            state.setupCacheSynchronizationCallback();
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
     * @return Whether the current synchronization scope on this thread holds changes not yet copied to the delegate caches
     */
    public static boolean isDirty()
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
            return getTargetCache().get(key);
        }

        final TransientCacheData existing = existingTcd();
        if (existing != null)
        {
            final ValueWrapper res = existing.getTransientCache().get(key);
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

        logger.debug("Fetching {} from delegate cache {}", key, getTargetCache().getName());
        final ValueWrapper fromRealCache = getTargetCache().get(key);

        if (!cacheCacheResult)
        {
            return fromRealCache;
        }

        // Avoid the delegate cache being utilized again for this transaction. A miss stays a miss; a cached null
        // (from a delegate allowing null values) stays a cached null.
        final ValueWrapper result = fromRealCache != null ? new ReadOnlyValueWrapper(fromRealCache.get()) : MISS;
        tcdForWrite().getTransientCache().put(key, result);
        return fromRealCache != null ? result : null;
    }

    /**
     * @return The transient data for this cache in the current scope, or null if this scope has not touched it
     */
    @Nullable
    private TransientCacheData existingTcd()
    {
        final TransactionCacheState state = transientData.get();
        return state != null ? state.find(getTargetCache()) : null;
    }

    private TransientCacheData tcdForWrite()
    {
        logger.trace("Getting transient cache for {}", getTargetCache().getName());
        return currentStateForWrite().get(getTargetCache());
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
    	if (!isTransactionalScope()) {
    		return getTargetCache().get(key, valueLoader);
    	}
        final ValueWrapper res = get(key);
        if (res != null)
        {
            return (T) res.get();
        }

        final T storedData = (T) new LoadFunction(valueLoader).apply(key);
        tcdForWrite().getTransientCache().put(key, new SimpleValueWrapper(storedData));
        return storedData;
    }

    @Override
    public void put(final @NonNull Object key, final Object value)
    {
    	if (!isTransactionalScope()) {
    		getTargetCache().put(key, value);
    		return;
    	}
        tcdForWrite().getTransientCache().put(key, new SimpleValueWrapper(value));
    }

    @Override
    @Nullable
    public ValueWrapper putIfAbsent(final @NonNull Object key, final Object value)
    {
        if (errorOnUnsafe && isTransactionalScope())
        {
            throw new IllegalStateException("putIfAbsent is not supported inside a transaction when errorOnUnsafe is enabled");
        }
        return getTargetCache().putIfAbsent(key, value);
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
            return getTargetCache().evictIfPresent(key);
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
            return getTargetCache().invalidate();
        }
        clear();
        return false;
    }

    @Override
    public void evict(final @NonNull Object key)
    {
    	if (!isTransactionalScope()) {
    		getTargetCache().evict(key);
    		return;
    	}
        tcdForWrite().getTransientCache().put(key, EvictMarker.INSTANCE);
    }

    @Override
    public void clear()
    {
    	if (!isTransactionalScope()) {
    		getTargetCache().clear();
    		return;
    	}
        final TransientCacheData tcd = tcdForWrite();
        tcd.setCleared();
        tcd.getTransientCache().clear();
    }

    /**
     * Copies one scope's transient changes to the delegate caches on commit. While its transaction is suspended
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
