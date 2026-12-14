package com.sohu.tv.mq.cloud.task;

import com.sohu.tv.mq.cloud.bo.CheckStatusEnum;
import com.sohu.tv.mq.cloud.bo.Cluster;
import com.sohu.tv.mq.cloud.bo.ClusterStat;
import com.sohu.tv.mq.cloud.bo.Proxy;
import com.sohu.tv.mq.cloud.service.ProxyService;
import com.sohu.tv.mq.cloud.util.MQCloudConfigHelper;
import com.sohu.tv.mq.cloud.util.Result;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Date;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Proxy多实例检测的单元测试。
 */
@RunWith(MockitoJUnitRunner.class)
public class ProxyMonitorTaskUnitTest {

    @Mock
    private ProxyService proxyService;

    @Mock
    private MQCloudConfigHelper mqCloudConfigHelper;

    private ClusterMonitorTask clusterMonitorTask;

    @Before
    public void setUp() {
        clusterMonitorTask = new ClusterMonitorTask();
        ReflectionTestUtils.setField(clusterMonitorTask, "proxyService", proxyService);
        ReflectionTestUtils.setField(clusterMonitorTask, "mqCloudConfigHelper", mqCloudConfigHelper);
        when(mqCloudConfigHelper.getProxyMonitorLink(1)).thenReturn("/proxy/1");
    }

    @Test
    public void shouldMarkProxyFailedWhenAllInstancesFail() {
        Cluster cluster = cluster(1);
        Proxy proxy = proxy("127.0.0.1:8080");
        when(proxyService.query(1)).thenReturn(Result.getResult(Arrays.asList(proxy)));
        when(proxyService.countCheck(eq(1), eq(proxy.getAddr()), eq(CheckStatusEnum.OK), any(Date.class)))
                .thenReturn(Result.getResult(0));
        when(proxyService.countCheck(eq(1), eq(proxy.getAddr()), eq(CheckStatusEnum.FAIL), any(Date.class)))
                .thenReturn(Result.getResult(2));

        ClusterStat clusterStat = ReflectionTestUtils.invokeMethod(clusterMonitorTask, "monitorProxy", cluster,
                2, new Date());

        Assert.assertNotNull(clusterStat);
        Assert.assertEquals(1, clusterStat.getStats().size());
        verify(proxyService).update(1, proxy.getAddr(), CheckStatusEnum.FAIL);
    }

    @Test
    public void shouldKeepProxyStatusWhenFailureVotesAreIncomplete() {
        Cluster cluster = cluster(1);
        Proxy proxy = proxy("127.0.0.1:8080");
        when(proxyService.query(1)).thenReturn(Result.getResult(Arrays.asList(proxy)));
        when(proxyService.countCheck(eq(1), eq(proxy.getAddr()), eq(CheckStatusEnum.OK), any(Date.class)))
                .thenReturn(Result.getResult(0));
        when(proxyService.countCheck(eq(1), eq(proxy.getAddr()), eq(CheckStatusEnum.FAIL), any(Date.class)))
                .thenReturn(Result.getResult(1));

        ClusterStat clusterStat = ReflectionTestUtils.invokeMethod(clusterMonitorTask, "monitorProxy", cluster,
                2, new Date());

        Assert.assertNull(clusterStat);
        verify(proxyService, never()).update(eq(1), eq(proxy.getAddr()), any(CheckStatusEnum.class));
    }

    private Cluster cluster(int id) {
        Cluster cluster = new Cluster();
        cluster.setId(id);
        cluster.setName("test-cluster");
        return cluster;
    }

    private Proxy proxy(String addr) {
        Proxy proxy = new Proxy();
        proxy.setCid(1);
        proxy.setAddr(addr);
        return proxy;
    }
}
