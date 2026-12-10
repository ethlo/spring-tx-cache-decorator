# Spring Transactional Cache Decorator

[![Maven Central](https://img.shields.io/maven-central/v/com.ethlo.cache/spring-tx-cache-decorator.svg)](https://central.sonatype.com/artifact/com.ethlo.cache/spring-tx-cache-decorator)
[![License](https://img.shields.io/github/license/ethlo/spring-tx-cache-decorator)](LICENSE)

Simple, transaction-aware cache decorator that holds cache values transiently until commit to avoid polluting the cache with invalid values in case of a rollback.

## Requirements
Java 17+ and Spring Framework 6.2+ (Spring Boot 3.4+). Built against Spring 6.2 and tested against 6.2 and 7.1.

## How to use
```java
final Cache myCache = myCacheManager.getCache("my-cache");
final Cache myWrappedCache = new EnhancedTransactionAwareCacheDecorator(myCache);

// or, with options
final Cache myWrappedCache = EnhancedTransactionAwareCacheDecorator.builder(myCache)
        .cacheDelegateReads(true)
        .build();
```

To make `@Cacheable`, `@CachePut` and `@CacheEvict` transaction-aware, register an `EnhancedTransactionAwareCacheManager` around your cache manager:

```java
@Bean
public CacheManager cacheManager()
{
    return new EnhancedTransactionAwareCacheManager(new ConcurrentMapCacheManager());
}
```

A benefit of knowing the transaction boundaries is that we can support caching of a value coming from the delegate cache, as it may be remote and impose roundtrip and deserialization costs compared to a simple Hashmap lookup. This will of course only be beneficial if the same value is accessed more than once inside the same transaction. This can be enabled with `cacheDelegateReads(true)` on the builder.

## Why not just use Spring's own [TransactionAwareCacheDecorator](https://docs.spring.io/spring/docs/current/javadoc-api/org/springframework/cache/transaction/TransactionAwareCacheDecorator.html)?

Spring's decorator has a massive flaw in that it does not keep cache changes visible inside the transaction. This means that if you populate your cache using `cache.put("foo", "bar")` and then subsequently perform `cache.get("foo")` you will get a `null` result. Or more worryingly, if the value was already set before this transaction started, you update it, you will still see the old value! It is not until after the transaction has committed that the cache returns the correct value. This has two major implications: Potentially performance (if the cache result is bypassed for each invocation) and definitely visibility/observability.

This decorator on the other hand, holds a transient cache for the duration of the transaction, and fetches the data from that before it attempts to fetch data from the actual cache. This allows you to have full caching performance and observability, and still the safety of only merging the transient data to the real cache in case of transaction commit.

| Operation | TransactionAwareCacheDecorator (Spring) | EnhancedTransactionAwareCacheDecorator (This)|
|------|-----|-----|
|`put` (new value)| ❌ Not visible| ✅ Visible |
|`put` (existing value)| ❌ Not visible| ✅ Visible |
|`evict` | ❌ Not visible| ✅ Visible|
|`clear` | ❌ Not visible| ✅ Visible|

## Will this make my cache transactional?
No, it will not. This decorator will just prevent the underlying cache to be populated with data before the transaction is committed. Also, the cache isolation can be considered `READ COMMITTED`, i.e. if another transaction updates the cache (and commits) it will be instantly visible, except if `cacheDelegateReads` is enabled and the value has already been read.

## Behaviour details
* **Nested and suspended transactions.** Each transaction scope has its own view. A `REQUIRES_NEW` transaction does not see the suspended outer transaction's uncommitted changes, and its own changes are applied when it commits (or discarded when it rolls back), independently of the outer transaction. The same applies to `NOT_SUPPORTED` scopes. `NESTED` (savepoint) transactions share their parent's view, and rolling back to a savepoint discards the cache changes made after it. This also applies to savepoints created with `TransactionStatus.createSavepoint()`.
* **`evictIfPresent` and `invalidate`** (used by `@CacheEvict(beforeInvocation = true)`) behave like `evict` and `clear` inside a transaction: visible immediately, applied on commit.
* **`putIfAbsent`** works against the transaction's view inside a transaction: an absent key is put transiently and written on commit. The delegate is not locked, so a value another transaction puts in the meantime is overwritten on commit.
* **After-commit callbacks.** Cache operations from other `afterCommit`/`afterCompletion` callbacks (including `@TransactionalEventListener`) reach the delegate cache.
* **Failures when applying changes.** Changes are copied to the delegate after the transaction has committed. Clears and evictions are applied first; a failing delegate operation is logged and does not stop the others or fail the caller.
* **`retrieve`** (asynchronous retrieval) is not transaction-aware and reads from the delegate.

## Migrating from 1.x
* Replace the boolean constructors with the builder: `new EnhancedTransactionAwareCacheDecorator(cache, true)` becomes `EnhancedTransactionAwareCacheDecorator.builder(cache).cacheDelegateReads(true).build()`.
* `errorOnUnsafe` is gone: `putIfAbsent` is now transactional (see above).
* The decorator implements `Cache` directly and no longer extends Spring's `TransactionAwareCacheDecorator`. The dependency is `spring-context` instead of `spring-context-support`.
* `EvictMarker`, `ReadOnlyValueWrapper`, `TransactionCacheState`, `TransientCacheData` and the static `reset()`/`isDirty()` methods are no longer public.
* Spring Framework 6.2 or later is required (Spring Boot 3.4+), for the savepoint callbacks used to support `NESTED` rollbacks.
* Use `EnhancedTransactionAwareCacheManager` instead of writing your own cache manager wrapper.

## References
* https://github.com/spring-projects/spring-framework/issues/17353
* https://commons.apache.org/proper/commons-transaction/apidocs/org/apache/commons/transaction/memory/TransactionalMapWrapper.html
