package com.fantasysea.clanservice.common.ratelimit

import com.fantasysea.clanservice.common.exception.BusinessException
import com.fantasysea.clanservice.common.exception.ErrorCode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import org.springframework.stereotype.Component

/**
 * InMemoryRateLimiter
 * 是一个进程内的固定时间窗口限流器（Spring @Component 单例）
 * ，用来防止设备或 IP 在短时间内频繁调用接口或发送 WebSocket 消息。
 * 它基于内存实现，不依赖 Redis 等外部组件。
 */
@Component
class InMemoryRateLimiter(private val clock: Clock) {
    companion object {
        /**
         * 最大窗口数量
         */
        const val MAX_ENTRIES = 10_000

        /**
         * 最大清理清理窗口数量
         */
        const val MAX_EVICTION_BATCH = 1_000

        /**
         * 非活跃窗口最大维持时间
         */
        val MAX_WINDOW: Duration = Duration.ofHours(1)
    }

    /**
     * 固定时间窗口
     */
    private data class Window(
        /**
         * 时间窗口开始时间
         */
        var startedAt: Instant,
        /**
         * 时间窗口进行了多少次请求
         */
        var count: Int
    )

    /**时间窗口容器*/
    private val windows = ConcurrentHashMap<String, Window>()

    /**
    暴露给外界的移除过期的非活跃窗口
     */
    @Synchronized
    fun evictExpired(now: Instant = clock.instant()) {
        evictExpiredInternal(now)
    }

    /**
     * 移除过期的非活跃窗口
     */
    private fun evictExpiredInternal(now: Instant) {
        windows.entries
            //转换为序列，当操作链过长时调用每一步的操作不会立即执行而是在最后一个消费函数触发时将序列中的每一个元素过一便操作链里的操作
            .asSequence()
            .filter {
                // 过滤 此刻时间在指定时间之后的数据（超时窗口）
                now.isAfter(it.value.startedAt.plus(MAX_WINDOW))
            }
            .take(MAX_EVICTION_BATCH)
            .map { it.key }
            .toList()
            .forEach(windows::remove)
    }

    /**
     * 检查传入的窗口
     */
    @Synchronized
    fun check(namespace: String, key: String, limit: Int, duration: Duration) {
        val now = clock.instant()
        val windowKey = "$namespace:$key"

        //若传入的窗口不存在就需要做好创建新窗口的准备（清除无效窗口，腾位置）
        if (!windows.containsKey(windowKey) && windows.size >= MAX_ENTRIES) {
            //当传入的窗口标识不存在且窗口数量超出了最大窗口数量时
            evictExpiredInternal(now)
            if (windows.size >= MAX_ENTRIES) {
                windows.entries.minByOrNull {
                    //返回集合中startedAt最小的值（找出开始时间最早的窗口）
                    it.value.startedAt
                }?.key?.let(windows::remove)
            }
        }
        /**重试等待时间*/
        var retryAfter = 1L
        /*是否允许*/
        var allowed = true
        //取出windowKey对应的值进行原子操作
        windows.compute(windowKey) { _, current ->
            val value = if (current == null
                //当前操作窗口的的有效时间不在当前时间之前 （已过期的窗口）
                || !now.isBefore(current.startedAt.plus(duration))
            ) {
                //创建一个新的窗口进行替换
                Window(now, 1)
            } else {
                //若当前的操作窗口还活跃的话则复用窗口进行请求
                current.count += 1
                current
            }
            if (value.count > limit) {
                //如果当前窗口的请求次数大于limit
                allowed = false
                //重试等待时间为当前时间和当前操作窗口活跃时间之间的插值。需要确保这个时间>=1
                retryAfter = Duration.between(
                    now,
                    value.startedAt.plus(duration)
                )
                    //转换为秒数
                    .seconds.coerceAtLeast(1)
            }
            value
        }
        //重试次数超出了限制不允许
        if (!allowed) throw BusinessException(ErrorCode.RATE_LIMITED, retryAfterSeconds = retryAfter)
    }
}
