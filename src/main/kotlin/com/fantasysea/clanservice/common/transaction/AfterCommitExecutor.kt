package com.fantasysea.clanservice.common.transaction

import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * AfterCommitExecutor 是 Spring
 *      TransactionSynchronizationManager 的一层轻量封装：让一段
 *      副作用（通常是 WebSocket 推送等外部通知）等到当前事务真
 *      正提交成功后再执行。
副作用（Side Effect） 指的是：一个函数或表达式除了返回结果之外，还对外部状态产生了可观察的影响。
一个函数或表达式 返回了结果还改变了外界的值 则为副作用
 */
@Component
class AfterCommitExecutor {
    /**
     *  先判断当前线程是否处于真实的数据库事务中，是：不执行 ；否：执行
     */
    fun execute(action: () -> Unit) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            //没有处于事务中直接执行
            action()
            return
        }
        //向Spring 注册事务同步回调，当当前的事务成功提交之后 自动执行 action
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCommit() = action()
        })
    }
}
