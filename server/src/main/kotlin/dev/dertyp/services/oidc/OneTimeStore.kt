package dev.dertyp.services.oidc

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import dev.dertyp.core.Pkce
import java.time.Clock
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

private const val MAX_ENTRIES = 100_000L

private fun <K : Any, V : Any> expiringCache(lifetime: Duration, clock: Clock): Cache<K, V> = Caffeine.newBuilder()
    .expireAfterWrite(lifetime.inWholeMilliseconds, TimeUnit.MILLISECONDS)
    .ticker { TimeUnit.MILLISECONDS.toNanos(clock.millis()) }
    .maximumSize(MAX_ENTRIES)
    .build()

class OneTimeStore<V : Any>(lifetime: Duration, clock: Clock) {
    private val entries: Cache<String, V> = expiringCache(lifetime, clock)

    fun put(value: V): String = Pkce.randomToken().also { entries.put(it, value) }

    fun take(key: String): V? = entries.asMap().remove(key)
}

class OneTimeStorePerOwner<O : Any, V : Any>(lifetime: Duration, clock: Clock) {
    private val values = OneTimeStore<V>(lifetime, clock)
    private val latestKeys: Cache<O, String> = expiringCache(lifetime, clock)

    fun put(owner: O, value: V): String = checkNotNull(
        latestKeys.asMap().compute(owner) { _, previous ->
            previous?.let(values::take)
            values.put(value)
        }
    )

    fun take(key: String): V? = values.take(key)
}
