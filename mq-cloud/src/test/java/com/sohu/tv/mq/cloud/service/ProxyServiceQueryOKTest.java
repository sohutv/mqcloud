package com.sohu.tv.mq.cloud.service;

import com.sohu.tv.mq.cloud.bo.CheckStatusEnum;
import com.sohu.tv.mq.cloud.bo.Proxy;
import com.sohu.tv.mq.cloud.dao.ProxyDao;
import com.sohu.tv.mq.cloud.util.Result;
import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;

import java.util.Arrays;
import java.util.List;

import static org.mockito.Mockito.when;

/**
 * ProxyService对Proxy可用列表的过滤和兜底测试。
 */
@RunWith(MockitoJUnitRunner.class)
public class ProxyServiceQueryOKTest {

    @Mock
    private ProxyDao proxyDao;

    @InjectMocks
    private ProxyService proxyService;

    @Test
    public void shouldKeepProxyListWhenAllProxiesAreMarkedFailed() {
        Proxy first = proxy("127.0.0.1:8080", CheckStatusEnum.FAIL.getStatus());
        Proxy second = proxy("127.0.0.1:8081", CheckStatusEnum.FAIL.getStatus());
        when(proxyDao.selectOKByClusterId(1)).thenReturn(Arrays.asList(first, second));

        Result<List<Proxy>> result = proxyService.queryOK(1);

        Assert.assertTrue(result.isOK());
        Assert.assertEquals(2, result.getResult().size());
        Assert.assertEquals(first.getAddr(), result.getResult().get(0).getAddr());
    }

    @Test
    public void shouldFilterFailedProxyWhenAnotherProxyIsAvailable() {
        Proxy failed = proxy("127.0.0.1:8080", CheckStatusEnum.FAIL.getStatus());
        Proxy available = proxy("127.0.0.1:8081", CheckStatusEnum.OK.getStatus());
        when(proxyDao.selectOKByClusterId(1)).thenReturn(Arrays.asList(failed, available));

        Result<List<Proxy>> result = proxyService.queryOK(1);

        Assert.assertTrue(result.isOK());
        Assert.assertEquals(1, result.getResult().size());
        Assert.assertEquals(available.getAddr(), result.getResult().get(0).getAddr());
    }

    private Proxy proxy(String addr, int checkStatus) {
        Proxy proxy = new Proxy();
        proxy.setCid(1);
        proxy.setAddr(addr);
        proxy.setCheckStatus(checkStatus);
        return proxy;
    }
}
