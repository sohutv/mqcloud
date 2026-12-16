alter table `broker_auto_update_step` add column `controller_enabled` int(4) NOT NULL DEFAULT '0' COMMENT '0:没有启用controller,1:启用了controller';
alter table `broker_auto_update_step` add column `status_check_ok_count` int(11) NOT NULL DEFAULT '-1' COMMENT '状态检查为成功的次数';
alter table `broker_auto_update_step` add column `status_check_max_count` int(11) NOT NULL DEFAULT '-1' COMMENT '状态检查最大次数，超过则认为失败';
alter table `broker_auto_update_step` add column `status_check_interval` int(11) NOT NULL DEFAULT '-1' COMMENT '状态检查间隔，单位秒';
alter table `audit_timespan_message_export` add column  `decode_type` int(4) DEFAULT '0' COMMENT '解码类型 0:默认解码, 1:bytes base64';
alter table `audit_http_consumer_config` add column `watch_enabled` tinyint(4) DEFAULT NULL COMMENT '0:不启用,1:启用';

alter table `consumer_config` add column `trace_enabled` tinyint(4) DEFAULT NULL COMMENT '0:不开启trace,1:开启trace';

CREATE TABLE IF NOT EXISTS `proxy_check` (
    `cid`          int(11) NOT NULL COMMENT '集群ID',
    `addr`         varchar(255) NOT NULL COMMENT 'Proxy地址',
    `instance_id`  varchar(128) NOT NULL COMMENT 'MQCloud实例标识',
    `check_status` tinyint(4) NOT NULL COMMENT '检测结果：1正常，2异常',
    `check_time`   datetime NOT NULL COMMENT '检测时间',
    UNIQUE KEY `p_cid_addr_instance` (`cid`, `addr`, `instance_id`),
    KEY `p_check_time` (`check_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8 COMMENT='Proxy多实例检测结果';

update `proxy` set `check_status` = 0, `check_time` = null;

insert ignore into `common_config`(`key`, `value`, `comment`)
values ('proxyMonitorInstanceCount', '1', '预期参与Proxy检测的MQCloud实例数，需配置为实际部署数量');
