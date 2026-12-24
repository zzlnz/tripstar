package com.zkry.planning.orchestration;

import com.zkry.planning.domain.PlanningJob;
import java.util.List;
import java.util.Optional;

/**
 * 规划任务状态外置存储抽象（L2 持久层，如 Redis Hash）。
 *
 * <p>编排器本地 {@code ConcurrentHashMap} 仅作 L1 热缓存，任务快照的跨实例共享、
 * 跨节点取消协同与服务重启恢复均由本接口提供支撑。
 */
public interface PlanningJobStore {

    /**
     * 持久化任务最新快照（写入 Hash 并刷新 TTL；非终态任务登记活跃索引，终态任务移出活跃索引）。
     */
    void save(PlanningJob job);

    /**
     * 按 {@code jobId} 从外置存储加载任务快照。
     */
    Optional<PlanningJob> load(String jobId);

    /**
     * 检查外置存储中任务是否已被其他实例标记为取消。
     */
    boolean isCancelled(String jobId);

    /**
     * 写入并续期当前实例的存活心跳，供其他实例或重启后判断任务原宿主是否已失联。
     */
    void heartbeatNode();

    /**
     * 优雅停机时主动注销当前实例心跳，使快速重启（小于心跳 TTL）时可立即识别并恢复孤儿任务。
     */
    default void unregisterNode() {
    }

    /**
     * 扫描外置活跃任务集合，找出原宿主实例已失联且尚未终态的任务用于启动恢复。
     */
    List<PlanningJob> findOrphanedActiveJobs();

    /**
     * 尝试抢占某任务的启动恢复执行权（多实例同时重启时防重复恢复）。
     */
    boolean tryClaimRecovery(String jobId);

    /**
     * 获取当前节点实例标识。
     */
    String instanceId();
}
