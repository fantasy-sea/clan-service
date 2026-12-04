package com.fantasysea.clanservice.session.repository

import com.fantasysea.clanservice.session.entity.RemoteSession
import com.fantasysea.clanservice.session.entity.RemoteSessionStatus
import jakarta.persistence.LockModeType
import java.time.Instant
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.data.domain.Pageable

interface RemoteSessionRepository : JpaRepository<RemoteSession, String> {
    //给指定的远程会话加上悲观写锁
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from RemoteSession s where s.id = :id")
    fun findByIdForUpdate(@Param("id") id: String): RemoteSession?

    @Query("select count(s) from RemoteSession s where s.status in :statuses and (s.controllerDeviceId = :deviceId or s.controlledDeviceId = :deviceId)")
    fun countActiveForDevice(
        @Param("deviceId") deviceId: String,
        @Param("statuses") statuses: Collection<RemoteSessionStatus>
    ): Long

    /**
    查询指定设备是否有在激活的远程会话
     */
    @Query("select s from RemoteSession s where s.status in :statuses and (s.controllerDeviceId = :deviceId or s.controlledDeviceId = :deviceId)")
    fun findActiveForDevice(
        @Param("deviceId") deviceId: String,
        @Param("statuses") statuses: Collection<RemoteSessionStatus>
    ): List<RemoteSession>

    /**
     *
     * 查询传入的这一对设备所有（无论控制还是被控）指定状态会话
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query(
        "select s from RemoteSession s " +
                "where s.status in :statuses " +
                "and (" +
                "s.controllerDeviceId in(:firstId,:secondId) " +
                "or s.controlledDeviceId in (:firstId,:secondId)" +
                ")"
    )
    fun findActiveForDevicesForUpdate(
        @Param("firstId") firstId: String,
        @Param("secondId") secondId: String,
        @Param("statuses") statuses: Collection<RemoteSessionStatus>,
    ): List<RemoteSession>

    /**
     * 查询远程会话中指定连接状态且在请求阶段过期之前的远程会话
     */
    fun findByStatusAndExpiresAtBefore(
        status: RemoteSessionStatus,
        now: Instant,
        pageable: Pageable
    ): List<RemoteSession>

    /**
     * 查询远程会话中指定连接状态且已建立连接过期之前的远程会话
     */
    fun findByStatusAndConnectExpiresAtBefore(
        status: RemoteSessionStatus,
        now: Instant,
        pageable: Pageable
    ): List<RemoteSession>

    /** 查询指定状态且 connectedAt 早于 cutoff 的会话，用于 CONNECTED 会话的最长时长兜底。 */
    fun findByStatusAndConnectedAtBefore(
        status: RemoteSessionStatus,
        cutoff: Instant,
        pageable: Pageable
    ): List<RemoteSession>

    /**
     * 查询远程会话中状态为指定状态范围的的会话
     */
    fun findByStatusIn(statuses: Collection<RemoteSessionStatus>, pageable: Pageable): List<RemoteSession>

    /**
     * cutoff：业务时效
     * pageable：springBoot 提供用于分页的特殊参数，不会被当作查询条件
     *查询远程会话状态为已结束、连接失败、被拒绝的会话
     */
    @Query(
        "select s from RemoteSession s where " +
                "(s.rejectedAt is not null and s.rejectedAt < :cutoff) or " +
                "(s.endedAt is not null and s.endedAt < :cutoff) or " +
                "(s.failedAt is not null and s.failedAt < :cutoff)",
    )
    fun findTerminalBefore(@Param("cutoff") cutoff: Instant, pageable: Pageable): List<RemoteSession>
}
