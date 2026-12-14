package com.sohu.tv.mq.cloud.task;

import com.sohu.tv.mq.cloud.bo.*;
import com.sohu.tv.mq.cloud.bo.UserWarn.WarnType;
import com.sohu.tv.mq.cloud.service.*;
import com.sohu.tv.mq.cloud.util.MQCloudConfigHelper;
import com.sohu.tv.mq.cloud.util.Result;
import com.sohu.tv.mq.util.CommonUtil;
import net.javacrumbs.shedlock.core.SchedulerLock;
import org.apache.commons.lang3.math.NumberUtils;
import org.apache.rocketmq.remoting.protocol.body.KVTable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.util.CollectionUtils;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 集群实例状态监控
 *
 * @Description:
 * @author zhehongyuan
 * @date 2018年10月11日
 */
public class ClusterMonitorTask {
    private final Logger logger = LoggerFactory.getLogger(this.getClass());

    @Autowired
    private AlertService alertService;

    @Autowired
    private ClusterService clusterService;

    @Autowired
    private NameServerService nameServerService;

    @Autowired
    private BrokerService brokerService;

    @Autowired
    private MQCloudConfigHelper mqCloudConfigHelper;

    @Autowired
    private ControllerService controllerService;

    @Autowired
    private ProxyService proxyService;

    /**
     * 每6分钟监控一次
     */
    @Scheduled(cron = "45 */6 * * * *")
    @SchedulerLock(name = "nameServerMonitor", lockAtMostFor = 345000, lockAtLeastFor = 345000)
    public void nameServerMonitor() {
        if (clusterService.getAllMQCluster() == null) {
            logger.warn("nameServerMonitor mqcluster is null");
            return;
        }
        long start = System.currentTimeMillis();
        List<ClusterStat> clusterStatList = new ArrayList<>();
        for (Cluster mqCluster : clusterService.getAllMQCluster()) {
            // 更新期间不再执行监控任务
            if (mqCluster.isBrokerUpdating()) {
                logger.info("cluster:{} monitor is pausing", mqCluster.getName());
                continue;
            }
            ClusterStat clusterStat = monitorNameServer(mqCluster);
            if (clusterStat != null) {
                clusterStatList.add(clusterStat);
            }
        }
        handleAlarmMessage(clusterStatList, WarnType.NAMESERVER_ERROR);
        logger.info("monitor NameServer end! use:{}ms", System.currentTimeMillis() - start);
    }

    /**
     * 每5分钟监控一次
     */
    @Scheduled(cron = "50 */5 * * * *")
    @SchedulerLock(name = "brokerMonitor", lockAtMostFor = 240000, lockAtLeastFor = 240000)
    public void brokerMonitor() {
        List<Cluster> clusters = clusterService.queryAll().getResult();
        if (CollectionUtils.isEmpty(clusters)) {
            logger.warn("brokerMonitor mqcluster is null");
            return;
        }
        long start = System.currentTimeMillis();
        // 缓存broker状态信息
        Map<Cluster, List<Broker>> clusterMap = new HashMap<>();
        List<ClusterStat> clusterStatList = new ArrayList<>();
        for (Cluster cluster : clusters) {
            // 更新期间不再执行broker监控任务
            if (cluster.isBrokerUpdating()) {
                logger.info("cluster:{} monitor is pausing", cluster.getName());
                continue;
            }
            Result<List<Broker>> brokerListResult = brokerService.query(cluster.getId());
            if (brokerListResult.isEmpty()) {
                continue;
            }
            List<Broker> brokerList = brokerListResult.getResult();
            ClusterStat clusterStat = monitorBroker(cluster, brokerList);
            if (clusterStat != null) {
                clusterStatList.add(clusterStat);
            }
            if (brokerList != null && !brokerList.isEmpty()) {
                clusterMap.put(cluster, brokerList);
            }
        }
        handleAlarmMessage(clusterStatList, WarnType.BROKER_ERROR);
        // broker偏移量预警
        brokerFallBehindWarn(clusterMap);
        logger.info("monitor broker end! use:{}ms", System.currentTimeMillis() - start);
    }

    /**
     * ping name server
     *
     * @param mqCluster
     */
    private ClusterStat monitorNameServer(Cluster mqCluster) {
        Result<List<NameServer>> nameServerListResult = nameServerService.query(mqCluster.getId());
        if (nameServerListResult.isEmpty()) {
            return null;
        }
        List<String> nameServerAddressList = new ArrayList<String>();
        for (NameServer ns : nameServerListResult.getResult()) {
            nameServerAddressList.add(ns.getAddr());
        }
        List<String> statList = new ArrayList<>();
        for (String addr : nameServerAddressList) {
            Result<?> result = retry(() -> nameServerService.healthCheck(mqCluster, addr));
            if (result.isOK()) {
                nameServerService.update(mqCluster.getId(), addr, CheckStatusEnum.OK);
            } else {
                nameServerService.update(mqCluster.getId(), addr, CheckStatusEnum.FAIL);
                statList.add(result.getMessage());
            }
        }
        if (statList.size() == 0) {
            return null;
        }
        ClusterStat clusterStat = new ClusterStat();
        clusterStat.setClusterLink(mqCloudConfigHelper.getNameServerMonitorLink(mqCluster.getId()));
        clusterStat.setClusterName(mqCluster.getName());
        clusterStat.setStats(statList);
        return clusterStat;
    }

    /**
     * ping Broker
     *
     * @param mqCluster
     */
    private ClusterStat monitorBroker(Cluster mqCluster, List<Broker> brokerList) {
        List<String> statList = new ArrayList<>();
        for (Broker broker : brokerList) {
            Result<KVTable> result = retry(() -> brokerService.fetchBrokerRuntimeStats(broker.getAddr(), mqCluster));
            KVTable kvTable = result.getResult();
            if (kvTable != null) {
                broker.setMaxOffset(NumberUtils.toLong(kvTable.getTable().get("commitLogMaxOffset")));
                brokerService.resetBrokerId(mqCluster, broker);
                brokerService.update(mqCluster.getId(), broker.getAddr(), CheckStatusEnum.OK, broker.getBrokerID());
            } else if (result.getException() != null) {
                brokerService.update(mqCluster.getId(), broker.getAddr(), CheckStatusEnum.FAIL, broker.getBrokerID());
                statList.add(broker.getBrokerName() + ":" + (broker.isMaster() ? "master" : "slave") + ":"
                        + broker.getAddr() + ";Exception: " + result.getException().getMessage());
            }
        }
        if (statList.size() == 0) {
            return null;
        }
        ClusterStat clusterStat = new ClusterStat();
        clusterStat.setClusterLink(mqCloudConfigHelper.getBrokerMonitorLink(mqCluster.getId()));
        clusterStat.setClusterName(mqCluster.getName());
        clusterStat.setStats(statList);
        return clusterStat;
    }

    /**
     * 处理报警信息
     *
     * @param clusterStatList
     * @param warnType
     */
    private void handleAlarmMessage(List<ClusterStat> clusterStatList, WarnType warnType) {
        if (clusterStatList.isEmpty()) {
            return;
        }
        // 发送并保持邮件预警
        Map<String, Object> paramMap = new HashMap<>();
        paramMap.put("list", clusterStatList);
        alertService.sendWarn(null, warnType, paramMap);
    }

    /**
     * broker最大offset预警
     *
     * @param clusterMap
     */
    private void brokerFallBehindWarn(Map<Cluster, List<Broker>> clusterMap) {
        if (clusterMap.isEmpty()) {
            return;
        }
        List<SlaveFallBehind> list = new ArrayList<>();
        for (Cluster cluster : clusterMap.keySet()) {
            List<Broker> brokerList = clusterMap.get(cluster);
            for (Broker broker : brokerList) {
                // slave跳过
                if (!broker.isMaster()) {
                    continue;
                }
                // 获取slave
                Broker slave = findSlave(broker, brokerList);
                // 无从节点或从节点宕机忽略落后情况
                if (slave == null || (slave.getCheckStatus() == CheckStatusEnum.FAIL.getStatus())) {
                    continue;
                }
                // 获取slave落后字节
                long fallBehindOffset = broker.getMaxOffset() - slave.getMaxOffset();
                if (fallBehindOffset <= mqCloudConfigHelper.getSlaveFallBehindSize()) {
                    continue;
                }
                SlaveFallBehind slaveFallBehind = new SlaveFallBehind();
                slaveFallBehind.setClusterName(cluster.getName());
                slaveFallBehind.setBrokerLink(mqCloudConfigHelper.getHrefLink(
                        mqCloudConfigHelper.getBrokerMonitorLink(cluster.getId()), broker.getBrokerName()));
                slaveFallBehind.setFallBehindOffset(fallBehindOffset);
                slaveFallBehind.setSlaveFallBehindSize(mqCloudConfigHelper.getSlaveFallBehindSize());
                list.add(slaveFallBehind);
            }
        }
        if (list.size() <= 0) {
            return;
        }
        Map<String, Object> paramMap = new HashMap<>();
        paramMap.put("list", list);
        alertService.sendWarn(null, WarnType.SLAVE_FALL_BEHIND, paramMap);
    }

    private Broker findSlave(Broker master, List<Broker> brokerList) {
        for (Broker broker : brokerList) {
            if (broker.isMaster()) {
                continue;
            }
            if (master.getBrokerName().equals(broker.getBrokerName())) {
                return broker;
            }
        }
        return null;
    }

    /**
     * 每6分钟监控一次
     */
    @Scheduled(cron = "20 */6 * * * *")
    @SchedulerLock(name = "controllerMonitor", lockAtMostFor = 345000, lockAtLeastFor = 345000)
    public void controllerMonitor() {
        if (clusterService.getAllMQCluster() == null) {
            logger.warn("controllerMonitor mqcluster is null");
            return;
        }
        long start = System.currentTimeMillis();
        List<ClusterStat> clusterStatList = new ArrayList<>();
        for (Cluster mqCluster : clusterService.getAllMQCluster()) {
            // 更新期间不再执行监控任务
            if (mqCluster.isBrokerUpdating()) {
                logger.info("cluster:{} monitor is pausing", mqCluster.getName());
                continue;
            }
            ClusterStat clusterStat = monitorController(mqCluster);
            if (clusterStat != null) {
                clusterStatList.add(clusterStat);
            }
        }
        handleAlarmMessage(clusterStatList, WarnType.CONTROLLER_ERROR);
        logger.info("monitor controller end! use:{}ms", System.currentTimeMillis() - start);
    }

    /**
     * ping controller
     *
     * @param mqCluster
     */
    private ClusterStat monitorController(Cluster mqCluster) {
        Result<List<Controller>> listResult = controllerService.query(mqCluster.getId());
        if (listResult.isEmpty()) {
            return null;
        }
        List<String> statList = new ArrayList<>();
        listResult.getResult().stream().forEach(controller -> {
            String addr = controller.getAddr();
            Result<?> result = retry(() -> controllerService.getControllerMetaData(mqCluster, addr));
            if (result.isOK()) {
                controllerService.update(mqCluster.getId(), addr, CheckStatusEnum.OK);
            } else {
                controllerService.update(mqCluster.getId(), addr, CheckStatusEnum.FAIL);
                statList.add(result.getMessage());
            }
        });
        if (statList.size() == 0) {
            return null;
        }
        ClusterStat clusterStat = new ClusterStat();
        clusterStat.setClusterLink(mqCloudConfigHelper.getControllerMonitorLink(mqCluster.getId()));
        clusterStat.setClusterName(mqCluster.getName());
        clusterStat.setStats(statList);
        return clusterStat;
    }

    /**
     * 每个MQCloud实例每分钟检测一次Proxy。
     *
     * 此任务不加分布式锁，确保所有实例都参与检测，并以本机IP作为实例标识分别保存检测结果。
     */
    @Scheduled(cron = "03 * * * * *")
    public void proxyCheck() {
        if (clusterService.getAllMQCluster() == null) {
            logger.warn("proxyCheck mqcluster is null");
            return;
        }
        long start = System.currentTimeMillis();
        for (Cluster mqCluster : clusterService.getAllMQCluster()) {
            // 更新期间不再执行监控任务
            if (mqCluster.isBrokerUpdating()) {
                logger.info("cluster:{} monitor is pausing", mqCluster.getName());
                continue;
            }
            checkProxy(mqCluster);
        }
        logger.info("check proxy end! instanceId:{}, use:{}ms", CommonUtil.IP, System.currentTimeMillis() - start);
    }

    /**
     * 检测指定集群的Proxy，并保存当前MQCloud实例的检测结果。
     *
     * 此处只记录当前实例的检测票，不直接修改Proxy的最终可用状态。
     *
     * @param mqCluster 待检测的集群
     */
    private void checkProxy(Cluster mqCluster) {
        Result<List<Proxy>> listResult = proxyService.query(mqCluster.getId());
        if (listResult.isEmpty()) {
            return;
        }
        listResult.getResult().stream().forEach(proxy -> {
            Result<?> result = retry(() -> proxyService.healthCheck(proxy.getAddr()), 2);
            if (result.isOK()) {
                proxyService.saveCheck(mqCluster.getId(), proxy.getAddr(), CommonUtil.IP, CheckStatusEnum.OK);
            } else {
                proxyService.saveCheck(mqCluster.getId(), proxy.getAddr(), CommonUtil.IP, CheckStatusEnum.FAIL);
            }
        });
    }

    /**
     * 汇总所有MQCloud实例的Proxy检测结果。
     *
     * ShedLock保证同一时刻只有一个实例执行汇总；使用最近两分钟的检测结果，避免检测任务短暂延迟导致误判。
     */
    @Scheduled(cron = "50 * * * * *")
    @SchedulerLock(name = "proxyMonitor", lockAtMostFor = 55000, lockAtLeastFor = 55000)
    public void proxyMonitor() {
        if (clusterService.getAllMQCluster() == null) {
            logger.warn("proxyMonitor mqcluster is null");
            return;
        }
        int instanceCount = mqCloudConfigHelper.getProxyMonitorInstanceCount();
        if (instanceCount <= 0) {
            logger.error("proxyMonitorInstanceCount:{} is invalid", instanceCount);
            return;
        }
        long start = System.currentTimeMillis();
        Date validTime = new Date(start - 2 * 60 * 1000L);
        List<ClusterStat> clusterStatList = new ArrayList<>();
        for (Cluster mqCluster : clusterService.getAllMQCluster()) {
            if (mqCluster.isBrokerUpdating()) {
                logger.info("cluster:{} proxy monitor is pausing", mqCluster.getName());
                continue;
            }
            ClusterStat clusterStat = monitorProxy(mqCluster, instanceCount, validTime);
            if (clusterStat != null) {
                clusterStatList.add(clusterStat);
            }
        }
        handleAlarmMessage(clusterStatList, WarnType.PROXY_ERROR);
        logger.info("monitor proxy end! instanceCount:{}, use:{}ms", instanceCount,
                System.currentTimeMillis() - start);
    }

    /**
     * 汇总指定集群中每个Proxy的有效检测票，并更新最终状态。
     *
     * 任一实例检测成功即恢复为可用；失败票等于预期实例数时才置为不可用；票数与配置不一致时保持原状态。
     *
     * @param mqCluster 集群信息
     * @param instanceCount 预期参与检测的MQCloud实例数
     * @param validTime 检测结果有效期的起始时间
     * @return 存在被判定为不可用的Proxy时返回告警信息，否则返回null
     */
    private ClusterStat monitorProxy(Cluster mqCluster, int instanceCount, Date validTime) {
        Result<List<Proxy>> listResult = proxyService.query(mqCluster.getId());
        if (listResult.isEmpty()) {
            return null;
        }
        List<String> statList = new ArrayList<>();
        listResult.getResult().forEach(proxy -> {
            Result<Integer> okCountResult = proxyService.countCheck(mqCluster.getId(), proxy.getAddr(),
                    CheckStatusEnum.OK, validTime);
            if (okCountResult.isNotOK()) {
                return;
            }
            // 任一实例检测成功，立即恢复Proxy状态，无需再统计失败票
            if (okCountResult.getResult() > 0) {
                proxyService.update(mqCluster.getId(), proxy.getAddr(), CheckStatusEnum.OK);
                return;
            }
            Result<Integer> failCountResult = proxyService.countCheck(mqCluster.getId(), proxy.getAddr(),
                    CheckStatusEnum.FAIL, validTime);
            if (failCountResult.isNotOK()) {
                return;
            }
            if (failCountResult.getResult() < instanceCount) {
                // 失败票数小于配置数时不修改Proxy当前状态
                logger.warn("proxy:{} failCount:{} is small than instanceCount:{}", proxy.getAddr(),
                        failCountResult.getResult(), instanceCount);
                return;
            }
            proxyService.update(mqCluster.getId(), proxy.getAddr(), CheckStatusEnum.FAIL);
            statList.add("addr:" + proxy.getAddr() + " is not alive");
        });
        if (statList.isEmpty()) {
            return null;
        }
        ClusterStat clusterStat = new ClusterStat();
        clusterStat.setClusterLink(mqCloudConfigHelper.getProxyMonitorLink(mqCluster.getId()));
        clusterStat.setClusterName(mqCluster.getName());
        clusterStat.setStats(statList);
        return clusterStat;
    }

    public <T> Result<T> retry(Supplier<Result<T>> supplier) {
        return retry(supplier, 3);
    }

    public <T> Result<T> retry(Supplier<Result<T>> supplier, int retryTimes) {
        Result<T> result = null;
        for (int i = 0; i < retryTimes; i++) {
            result = supplier.get();
            if (result != null && result.isOK()) {
                return result;
            }
            if (i < retryTimes - 1) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    return result;
                }
            }
        }
        return result;
    }
}
