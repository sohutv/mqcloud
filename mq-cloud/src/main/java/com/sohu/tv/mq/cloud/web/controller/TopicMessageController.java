package com.sohu.tv.mq.cloud.web.controller;

import com.google.common.base.Joiner;
import com.sohu.tv.mq.cloud.bo.*;
import com.sohu.tv.mq.cloud.bo.Audit.TypeEnum;
import com.sohu.tv.mq.cloud.mq.DefaultCallback;
import com.sohu.tv.mq.cloud.mq.MQAdminTemplate;
import com.sohu.tv.mq.cloud.service.*;
import com.sohu.tv.mq.cloud.util.*;
import com.sohu.tv.mq.cloud.web.controller.param.DelayCancelParam;
import com.sohu.tv.mq.cloud.web.controller.param.MessageParam;
import com.sohu.tv.mq.cloud.web.controller.param.PaginationParam;
import com.sohu.tv.mq.cloud.web.controller.param.TimespanMessageExportParam;
import com.sohu.tv.mq.cloud.web.vo.DecodedTimerMessageVo;
import com.sohu.tv.mq.cloud.web.vo.TraceViewVO;
import com.sohu.tv.mq.cloud.web.vo.TraceViewVO.RequestViewVO;
import com.sohu.tv.mq.cloud.web.vo.UserInfo;
import com.sohu.tv.mq.util.CommonUtil;
import com.sohu.tv.mq.util.JSONUtil;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.MutableTriple;
import org.apache.rocketmq.common.MixAll;
import org.apache.rocketmq.common.message.MessageClientIDSetter;
import org.apache.rocketmq.remoting.protocol.admin.TopicOffset;
import org.apache.rocketmq.remoting.protocol.admin.TopicStatsTable;
import org.apache.rocketmq.remoting.protocol.body.ClusterInfo;
import org.apache.rocketmq.remoting.protocol.body.Connection;
import org.apache.rocketmq.remoting.protocol.body.ConsumerConnection;
import org.apache.rocketmq.remoting.protocol.body.ConsumerRunningInfo;
import org.apache.rocketmq.tools.admin.MQAdminExt;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.util.CollectionUtils;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.io.IOException;
import java.text.ParseException;
import java.util.*;
import java.util.stream.Collectors;

import static com.sohu.tv.mq.cloud.service.MessageService.RMQ_SYS_WHEEL_TIMER;

/**
 * topic消息
 * 
 * @Description:
 * @author yongfeigao
 * @date 2018年8月21日
 */
@Controller
@RequestMapping("/topic/message")
public class TopicMessageController extends ViewController {

    public static final int TIME_SPAN = 5 * 60 * 1000;

    @Autowired
    private MQCloudConfigHelper mqCloudConfigHelper;

    @Autowired
    private MessageService messageService;

    @Autowired
    private TopicService topicService;

    @Autowired
    private ClusterService clusterService;

    @Autowired
    private MQAdminTemplate mqAdminTemplate;

    @Autowired
    private UserConsumerService userConsumerService;

    @Autowired
    private AuditService auditService;

    @Autowired
    private CancelUniqIdService cancelUniqIdService;

    @Autowired
    private AlertService alertService;

    @Autowired
    private UserProducerService userProducerService;

    @Autowired
    private ConsumerService consumerService;

    @Autowired
    private MessageExportService messageExportService;

    /**
     * 发送一条 Topic 消息。仅管理员或该 Topic 的生产者可用，不经过审核流程。
     */
    @ResponseBody
    @RequestMapping(value = "/send", method = RequestMethod.POST)
    public Result<?> send(UserInfo userInfo,
                          @RequestParam("tid") long tid,
                          @RequestParam("message") String message,
                          @RequestParam(name = "deliveryTime", required = false) String deliveryTime) {
        long deliveryTimestamp = 0;
        if (!StringUtils.isBlank(deliveryTime)) {
            try {
                deliveryTimestamp = DateUtil.getFormat(DateUtil.YMD_DASH_BLANK_HMS_COLON).parse(deliveryTime).getTime();
                long leftTime = deliveryTimestamp - System.currentTimeMillis();
                if (leftTime > (3 * 24 * 3600 * 1000L + 600 * 1000L)) {
                    return Result.getResult(Status.PARAM_ERROR).setMessage("投递时间不能超过3天");
                } else if (leftTime <= 10000) {
                    deliveryTimestamp = 0;
                }
            } catch (ParseException e) {
                logger.error("parse deliveryTime error, deliveryTime:{}", deliveryTime, e);
                return Result.getResult(Status.PARAM_ERROR).setMessage("投递时间格式错误，应为yyyy-MM-dd HH:mm:ss");
            }
        }
        return messageService.send(userInfo, tid, message, deliveryTimestamp);
    }

    @RequestMapping("/send/index")
    public String sendIndex(UserInfo userInfo, @RequestParam("tid") long tid, Map<String, Object> map) {
        setResult(map, "tid", tid);
        return viewModule() + "/send";
    }

    /**
     * 首页
     * 
     * @return
     * @throws Exception
     */
    @RequestMapping("/index")
    public String index(UserInfo userInfo,
            @RequestParam("tid") int tid,
            @RequestParam(name = "liteTopic", required = false) String liteTopic,
            Map<String, Object> map) throws Exception {
        String view = viewModule() + "/index";
        // 获取topic
        Result<Topic> topicResult = topicService.queryTopic(tid);
        if (!topicResult.isOK()) {
            setResult(map, Result.getResult(Status.NO_RESULT));
            return view;
        }
        Topic topic = topicResult.getResult();
        MessageQueryCondition messageQueryCondition = new MessageQueryCondition();
        messageQueryCondition.setCid(topic.getClusterId());
        messageQueryCondition.setTopic(topic.getName());
        if (liteTopic != null) {
            liteTopic = CommonUtil.buildLmqTopic(topic.getName(), liteTopic);
            messageQueryCondition.setLiteTopic(liteTopic);
        }
        // 舍掉毫秒
        long now = System.currentTimeMillis() / 1000 * 1000;
        long startTime = now - TIME_SPAN;
        messageQueryCondition.setStart(startTime);
        messageQueryCondition.setEnd(now);
        setResult(map, messageQueryCondition);

        // 获取集群信息
        Cluster cluster = clusterService.getMQClusterById(topic.getClusterId());
        ClusterInfo clusterInfo = mqAdminTemplate.execute(new DefaultCallback<ClusterInfo>() {
            public ClusterInfo callback(MQAdminExt mqAdmin) throws Exception {
                return mqAdmin.examineBrokerClusterInfo();
            }

            public Cluster mqCluster() {
                return cluster;
            }
        });
        int brokerSize = clusterInfo.getBrokerAddrTable().size();
        setResult(map, "brokerSize", brokerSize);

        // 获取topic最大偏移量
        TopicStatsTable topicStatsTable = topicService.stats(cluster, liteTopic == null ? topic.getName() : liteTopic);
        if (topicStatsTable != null) {
            long maxOffset = 0;
            for (TopicOffset topicOffset : topicStatsTable.getOffsetTable().values()) {
                if (maxOffset < topicOffset.getMaxOffset()) {
                    maxOffset = topicOffset.getMaxOffset();
                }
            }
            messageQueryCondition.setMaxOffset(maxOffset);
        }

        // 设置是否是消费者
        setConsumer(userInfo, map, tid);
        setTraceEnabled(map, topic.traceEnabled());
        setResult(map, "cluster", cluster);
        setResult(map, "msgType", topic.getMsgType());
        return view;
    }

    /**
     * 搜索
     * 
     * @return
     * @throws Exception
     */
    @RequestMapping("/search")
    public String search(UserInfo userInfo,
            HttpServletRequest request,
            HttpServletResponse response,
            @RequestParam("startTime") Long startTime,
            @RequestParam("endTime") Long endTime,
            @RequestParam("append") boolean append,
            @RequestParam(name = "key", required = false) String key,
            @RequestParam(name = "messageParam") String messageParam,
            Map<String, Object> map) throws Exception {
        String view = viewModule() + "/search";
        // 解析参数对象
        if (StringUtils.isEmpty(key)) {
            key = null;
        } else {
            key = key.trim();
        }
        MessageQueryCondition messageQueryCondition = parseParam(startTime, endTime, key, messageParam, append);
        if (messageQueryCondition == null) {
            setResult(map, Result.getResult(Status.PARAM_ERROR));
            return view;
        }
        // 消息查询
        Result<MessageData> result = messageService.queryMessage(messageQueryCondition, false);
        setResult(map, result);
        setTraceEnabled(map, messageQueryCondition.getTopic());
        return view;
    }

    /**
     * 搜索
     *
     * @return
     * @throws Exception
     */
    @RequestMapping("/timerWheel/search")
    public String timerWheelSearch(UserInfo userInfo,
                         HttpServletRequest request,
                         HttpServletResponse response,
                         @RequestParam("timerWheelStartTime") Long startTime,
                         @RequestParam("timerWheelEndTime") Long endTime,
                         @RequestParam("append") boolean append,
                         @RequestParam(name = "timerWheelKey", required = false) String key,
                         @RequestParam(name = "messageParam") String messageParam,
                         @RequestParam(name = "showSysMsg", required = false) boolean showSysMsg,
                         Map<String, Object> map) throws Exception {
        String view = viewModule() + "/timerWheelSearch";
        // 解析参数对象
        if (StringUtils.isEmpty(key)) {
            key = null;
        } else {
            key = key.trim();
        }
        MessageQueryCondition messageQueryCondition = parseParam(startTime, endTime, key, messageParam, append);
        if (messageQueryCondition == null) {
            setResult(map, Result.getResult(Status.PARAM_ERROR));
            return view;
        }
        messageQueryCondition.setTimerWheelSearch(true);
        messageQueryCondition.setShowSysMessage(showSysMsg);
        // 消息查询
        Result<MessageData> result = messageService.queryMessage(messageQueryCondition, false);
        // 消息标记
        MessageData messageData = result.getResult();
        Optional.ofNullable(result.getResult())
                .ifPresent(t -> {
                    List<DecodedMessage> msgList = messageData.getMsgList();
                    List<DecodedMessage> msgListVo = new ArrayList<>(msgList.size());
                    for (DecodedMessage decodedMessage : msgList) {
                        DecodedTimerMessageVo decodedMessageVo = new DecodedTimerMessageVo(decodedMessage);
                        Result<CancelUniqId> cancelResult = cancelUniqIdService.queryOneByUniqId(decodedMessage.getMsgId());
                        boolean isCancel = cancelResult.isOK() && cancelResult.getResult() != null;
                        decodedMessageVo.initTimerDeliverTimeDesc(showSysMsg, isCancel, false);
                        msgListVo.add(decodedMessageVo);
                    }
                    messageData.setMsgList(msgListVo);
                });
        setResult(map, result);
        setTraceEnabled(map, messageQueryCondition.getTopic());
        return view;
    }

    @RequestMapping("/timerWheel/searchRollTrace")
    public String timerWheelSearch(UserInfo userInfo,
                                   HttpServletRequest request,
                                   HttpServletResponse response,
                                   @RequestParam(name = "messageParam") String messageParam,
                                   @RequestParam(name = "cid") Long cid,
                                   @RequestParam("traceUniqKey") String traceUniqKey,
                                   Map<String, Object> map) throws Exception {
        String view = viewModule() + "/timerWheelRollTraceSearch";
        // 参数进行trim
        if (StringUtils.isEmpty(traceUniqKey)) {
            setResult(map, Result.getResult(Status.PARAM_ERROR));
            return view;
        }
        // 解析uniqKey
        Long beginTime = 0L;
        try {
            beginTime = MessageClientIDSetter.getNearlyTimeFromID(traceUniqKey).getTime() - 5 * 60 * 1000L;
        } catch (Exception e) {
            setResult(map, Result.getResult(Status.PARAM_ERROR));
            return view;
        }
        Cluster cluster = clusterService.getMQClusterById(cid);
        long now = System.currentTimeMillis();
        // 查询原始消息
        Result<List<DecodedMessage>> originalTimerMessageResult = messageService.queryMessageByKey(cluster,
                RMQ_SYS_WHEEL_TIMER, traceUniqKey, beginTime, now, true);
        if (originalTimerMessageResult.isEmpty()) {
            setResult(map, originalTimerMessageResult);
            return view;
        }
        List<DecodedMessage> result = originalTimerMessageResult.getResult();
        // 查询对应的取消类的消息
        String realTopic = originalTimerMessageResult.getResult().get(0).getRealTopic();
        String key = realTopic + "_" + traceUniqKey;
        Result<List<DecodedMessage>> cancelTimerMessageResult = messageService.queryMessageByKey(cluster,
                RMQ_SYS_WHEEL_TIMER, key, beginTime, now);
        if (cancelTimerMessageResult.isNotEmpty()) {
            result.addAll(cancelTimerMessageResult.getResult());
        }
        // 排序，按照存储时间排序
        Collections.sort(result, new Comparator<DecodedMessage>() {
            @Override
            public int compare(DecodedMessage o1, DecodedMessage o2) {
                return (int) (o1.getStoreTimestamp() - o2.getStoreTimestamp());
            }
        });
        // 转换为前端展示的对象
        List<DecodedMessage> msgListVo = new ArrayList<>(result.size());
        for (int i = 0; i < result.size(); i++) {
            DecodedMessage decodedMessage = result.get(i);
            DecodedTimerMessageVo decodedMessageVo = new DecodedTimerMessageVo(decodedMessage);
            msgListVo.add(decodedMessageVo);
        }
        // 按照不同的消息类型进行话术组装
        Map<Boolean, List<DecodedMessage>> resultGroup = msgListVo.stream().collect(Collectors.partitioningBy(t -> {
            DecodedTimerMessageVo vo = (DecodedTimerMessageVo) t;
            return vo.isSysCancelMessage();
        }));
        for (Map.Entry<Boolean, List<DecodedMessage>> entry : resultGroup.entrySet()) {
            for (int i = 0; i < entry.getValue().size(); i++) {
                DecodedTimerMessageVo decodedMessageVo = (DecodedTimerMessageVo) entry.getValue().get(i);
                Result<CancelUniqId> cancelResult = cancelUniqIdService.queryOneByUniqId(decodedMessageVo.getMsgId());
                boolean isCancel = cancelResult.isOK() && cancelResult.getResult() != null;
                decodedMessageVo.initTimerDeliverTimeDesc(true, isCancel, i != entry.getValue().size() - 1);
            }
        }
        MessageQueryCondition messageQueryCondition = parseParam(0L, 1L, null, messageParam, false);
        setResult(map, msgListVo);
        setTraceEnabled(map, messageQueryCondition.getTopic());
        return view;
    }

    /**
     * 根据msgId查询消息
     * 
     * @return
     * @throws Exception
     */
    @RequestMapping("/id/search")
    public String view(UserInfo userInfo,
            HttpServletRequest request,
            HttpServletResponse response,
            @RequestParam("topic") String topic,
            @RequestParam("cid") int cid,
            @RequestParam(name = "msgId") String msgId,
            @RequestParam(name = "messageParam") String messageParam,
            Map<String, Object> map) throws Exception {
        String view = viewModule() + "/idSearch";
        Cluster cluster = clusterService.getMQClusterById(cid);
        msgId = msgId.trim();
        // 消息查询
        Result<?> result = messageService.queryMessage(cluster, topic, msgId);
        setResult(map, result);
        MessageQueryCondition messageQueryCondition = parseParam(0L, 1L, null, messageParam, false);
        if (messageQueryCondition != null) {
            setTraceEnabled(map, messageQueryCondition.getTopic());
        }
        return view;
    }
    
    /**
     * 查询线程消息
     * 
     * @return
     * @throws Exception
     */
    @RequestMapping("/thread/message")
    public String threadMessage(UserInfo userInfo,
            HttpServletRequest request,
            HttpServletResponse response,
            @RequestParam("topic") String topic,
            @RequestParam("cid") int cid,
            @RequestParam(name = "msgId") String msgId,
            Map<String, Object> map) throws Exception {
        String view = viewModule() + "/threadMsg";
        Cluster cluster = clusterService.getMQClusterById(cid);
        msgId = msgId.trim();
        // 消息查询
        Result<?> result = messageService.queryMessage(cluster, topic, msgId);
        setResult(map, result);
        return view;
    }

    /**
     * key搜索
     * 
     * @return
     * @throws Exception
     */
    @RequestMapping("/key/search")
    public String keySearch(UserInfo userInfo,
            HttpServletRequest request,
            HttpServletResponse response,
            @RequestParam("topic") String topic,
            @RequestParam("keyStartTime") Long beginTime,
            @RequestParam("keyEndTime") Long endTime,
            @RequestParam(name = "cid", required = false) Integer cid,
            @RequestParam(name = "msgKey") String msgKey,
            Map<String, Object> map) throws Exception {
        String view = viewModule() + "/keySearch";
        if (cid == null) {
            Result<Topic> topicResult = topicService.queryTopic(topic);
            if (topicResult.isOK()) {
                cid = topicResult.getResult().getClusterId();
            }
        }
        Cluster cluster = clusterService.getMQClusterById(cid);
        // 时间点
        if (beginTime == 0 || endTime == 0 || beginTime > endTime) {
            setResult(map, Result.getResult(Status.PARAM_ERROR));
        } else {
            msgKey = msgKey.trim();
            // 消息查询
            Result<List<DecodedMessage>> result = messageService.queryMessageByKey(cluster, topic, msgKey, beginTime,
                    endTime);
            setResult(map, result);
            setTraceEnabled(map, topic);
        }
        return view;
    }

    private void setTraceEnabled(Map<String, Object> map, String topic) {
        setTraceEnabled(map, traceEnabled(topic));
    }

    private void setTraceEnabled(Map<String, Object> map, boolean traceEnabled) {
        setResult(map, "traceEnabled", traceEnabled);
    }

    private boolean traceEnabled(String topic) {
        Result<Topic> topicResult = topicService.queryTopic(topic);
        return topicResult.isOK() && topicResult.getResult().traceEnabled();
    }

    /**
     * trace搜索
     * 
     * @return
     * @throws Exception
     */
    @RequestMapping("/trace/search")
    public String traceSearch(UserInfo userInfo,
            HttpServletRequest request,
            HttpServletResponse response,
            @RequestParam("topic") String topic,
            @RequestParam("traceStartTime") Long beginTime,
            @RequestParam("traceEndTime") Long endTime,
            @RequestParam(name = "traceKey") String msgKey,
            Map<String, Object> map) throws Exception {
        String view = viewModule() + "/traceSearch";
        // 时间点
        if (beginTime == 0 || endTime == 0 || beginTime > endTime) {
            setResult(map, Result.getResult(Status.PARAM_ERROR));
            return view;
        }
        // topic校验
        Result<Topic> topicResult = topicService.queryTopic(topic);
        String traceTopic = CommonUtil.buildTraceTopic(topic);
        Result<Topic> traceTopicResult = topicService.queryTopic(traceTopic);
        if (topicResult.isNotOK() || traceTopicResult.isNotOK()) {
            setResult(map, traceTopicResult);
            return view;
        }
        // 消息查询
        msgKey = msgKey.trim();
        Cluster cluster = clusterService.getMQClusterById(traceTopicResult.getResult().getClusterId());
        Result<List<DecodedMessage>> decodedMessageListResult = messageService.queryMessageByKey(cluster, traceTopic,
                msgKey, beginTime, endTime);
        if (decodedMessageListResult.isEmpty()) {
            setResult(map, null);
            return view;
        }
        // 消息分组
        Map<String, TraceViewVO> viewMap = messageService.groupTraceMessage(decodedMessageListResult.getResult(),
                msgKey);
        setResult(map, viewMap);
        // 管理员直接返回
        if (userInfo.getUser().isAdmin() || topicResult.getResult().isLiteParentTopic()) {
            return view;
        }
        Result<UserProducer> userProducerResult = userProducerService.findUserProducer(userInfo.getUser().getId(),
                topicResult.getResult().getId());
        // 生产者直接返回
        if (userProducerResult.isOK()) {
            return view;
        }
        // 过滤消费者
        Result<List<Consumer>> consumerListResult = consumerService.queryUserTopicConsumer(userInfo.getUser().getId(),
                topicResult.getResult().getId());
        if (consumerListResult.isEmpty()) {
            setResult(map, null);
            return view;
        }
        filter(viewMap.values(), consumerListResult.getResult());
        return view;
    }

    /**
     * 过滤消费者
     * 
     * @param traceViewVOCollection
     * @param consumerList
     */
    private void filter(Collection<TraceViewVO> traceViewVOCollection, List<Consumer> consumerList) {
        for (TraceViewVO traceViewVO : traceViewVOCollection) {
            List<RequestViewVO> requestViewVOList = traceViewVO.getConsumerRequestViewList();
            if (requestViewVOList == null) {
                continue;
            }
            Iterator<RequestViewVO> iterator = requestViewVOList.iterator();
            while (iterator.hasNext()) {
                RequestViewVO requestViewVO = iterator.next();
                boolean found = false;
                for (Consumer consumer : consumerList) {
                    if (StringUtils.isNotEmpty(requestViewVO.getGroup()) &&
                            consumer.getName().equals(requestViewVO.getGroup())) {
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    iterator.remove();
                }
            }
        }
    }

    /**
     * 组装参数
     * 
     * @param key
     * @return
     * @throws IOException
     */
    private MessageQueryCondition parseParam(Long startTime, Long endTime, String key, String messageParam,
            boolean append) throws IOException {
        if (endTime < startTime) {
            return null;
        }
        // 解析对象
        String json = CompressUtil.uncompress(messageParam);
        MessageQueryCondition messageQueryCondition = JSONUtil.parse(json, MessageQueryCondition.class);
        if (append) {
            messageQueryCondition.prepareForSearch();
            return messageQueryCondition;
        }
        messageQueryCondition.reset();
        messageQueryCondition.setStart(startTime);
        messageQueryCondition.setEnd(endTime);
        if (StringUtils.isNotEmpty(key)) {
            messageQueryCondition.setKey(key);
        }
        return messageQueryCondition;
    }

    /**
     * 消息轨迹
     * 
     * @return
     * @throws Exception
     */
    @RequestMapping(value = "/track", method = RequestMethod.POST)
    public String track(UserInfo userInfo, @Valid MessageParam messageParam, @Valid PaginationParam paginationParam,
                        Map<String, Object> map) throws Exception {
        String view = viewModule() + "/track";
        setPagination(map, paginationParam);
        Result<?> trackResult = messageService.track(messageParam, paginationParam);
        setResult(map, trackResult);
        FreemarkerUtil.set("splitUtil", SplitUtil.class, map);
        return view;
    }

    /**
     * 根据偏移量搜索
     * 
     * @return
     * @throws Exception
     */
    @RequestMapping("/offset/search")
    public String offsetSearch(UserInfo userInfo,
            HttpServletRequest request,
            HttpServletResponse response,
            @RequestParam("offsetStart") Long offsetStart,
            @RequestParam("offsetEnd") Long offsetEnd,
            @RequestParam(name = "offsetKey", required = false) String key,
            @RequestParam("append") boolean append,
            @RequestParam("toBrokerName") String toBrokerName,
            @RequestParam("toQueue") int toQueue,
            @RequestParam(name = "messageParam", required = false) String messageParam,
            Map<String, Object> map) throws Exception {
        String view = viewModule() + "/offsetSearch";
        // 解析参数对象
        if (StringUtils.isEmpty(key)) {
            key = null;
        } else {
            key = key.trim();
        }
        MessageQueryCondition messageQueryCondition = parseParam(offsetStart, offsetEnd, key, messageParam, append);
        if (messageQueryCondition == null) {
            setResult(map, Result.getResult(Status.PARAM_ERROR));
            return view;
        }
        resetBrokerAndQueueCondition(toBrokerName, toQueue, messageQueryCondition);
        // 消息查询
        Result<MessageData> result = messageService.queryMessage(messageQueryCondition, true);
        setResult(map, result);
        setTraceEnabled(map, messageQueryCondition.getTopic());
        return view;
    }

    /**
     * 根据偏移量搜索某个retry topic
     * 
     * @return
     * @throws Exception
     */
    @RequestMapping("/retry/search/offset")
    public String retrySearchOffset(UserInfo userInfo,
            HttpServletRequest request,
            HttpServletResponse response,
            @RequestParam("toCid") int cid,
            @RequestParam("toTopic") String topic,
            @RequestParam("offsetStart") Long offsetStart,
            @RequestParam("offsetEnd") Long offsetEnd,
            @RequestParam(name = "toKey", required = false) String key,
            @RequestParam("toAppend") boolean append,
            @RequestParam("toBrokerName") String toBrokerName,
            @RequestParam("toQueue") int toQueue,
            @RequestParam(name = "toMessageParam", required = false) String messageParam,
            Map<String, Object> map) throws Exception {
        String view = viewModule() + "/retrySearchOffset";
        MessageQueryCondition messageQueryCondition = null;
        if (StringUtils.isEmpty(messageParam)) {
            messageQueryCondition = new MessageQueryCondition();
            messageQueryCondition.setCid(cid);
            messageQueryCondition.setTopic(topic);
            messageQueryCondition.setStart(offsetStart);
            messageQueryCondition.setEnd(offsetEnd);
            messageQueryCondition.reset();
            if (StringUtils.isNotEmpty(key)) {
                messageQueryCondition.setKey(key);
            }
        } else {
            messageQueryCondition = parseParam(offsetStart, offsetEnd, key, messageParam, append);
        }
        if (messageQueryCondition == null) {
            setResult(map, Result.getResult(Status.PARAM_ERROR));
            return view;
        }
        resetBrokerAndQueueCondition(toBrokerName, toQueue, messageQueryCondition);
        messageQueryCondition.setTopic(topic);

        // 消息查询
        Result<MessageData> result = messageService.queryMessage(messageQueryCondition, true);
        setResult(map, result);
        return view;
    }

    /**
     * 根据偏移量搜索延时队列
     * 
     * @return
     * @throws Exception
     */
    @RequestMapping("/delay/offset/search")
    public String delaySearchOffset(UserInfo userInfo,
            HttpServletRequest request,
            HttpServletResponse response,
            @RequestParam("offsetStart") Long offsetStart,
            @RequestParam("offsetEnd") Long offsetEnd,
            @RequestParam("append") boolean append,
            @RequestParam("toBrokerName") String toBrokerName,
            @RequestParam("toQueue") int toQueue,
            @RequestParam(name = "messageParam", required = false) String messageParam,
            Map<String, Object> map) throws Exception {
        String view = viewModule() + "/delaySearchOffset";
        MessageQueryCondition messageQueryCondition = parseParam(offsetStart, offsetEnd, null, messageParam, append);
        if (messageQueryCondition == null) {
            setResult(map, Result.getResult(Status.PARAM_ERROR));
            return view;
        }
        resetBrokerAndQueueCondition(toBrokerName, toQueue, messageQueryCondition);
        // 消息查询
        Result<MessageData> result = messageService.queryMessage(messageQueryCondition, true);
        setResult(map, result);
        return view;
    }

    /**
     * 根据时间搜索某个retry topic
     * 
     * @return
     * @throws Exception
     */
    @RequestMapping("/retry/search/time")
    public String retrySearchTime(UserInfo userInfo,
            HttpServletRequest request,
            HttpServletResponse response,
            @RequestParam("toCid") int cid,
            @RequestParam("toTopic") String topic,
            @RequestParam("startTime") Long startTime,
            @RequestParam("endTime") Long endTime,
            @RequestParam(name = "key", required = false) String key,
            @RequestParam("toAppend") boolean append,
            @RequestParam(name = "toMessageParam", required = false) String messageParam,
            Map<String, Object> map) throws Exception {
        String view = viewModule() + "/retrySearchTime";
        // 解析参数对象
        if (StringUtils.isEmpty(key)) {
            key = null;
        } else {
            key = key.trim();
        }
        if (endTime > System.currentTimeMillis()) {
            endTime = System.currentTimeMillis();
        }
        MessageQueryCondition messageQueryCondition = null;
        if (StringUtils.isEmpty(messageParam)) {
            messageQueryCondition = new MessageQueryCondition();
            messageQueryCondition.setCid(cid);
            messageQueryCondition.setTopic(topic);
            messageQueryCondition.setStart(startTime);
            messageQueryCondition.setEnd(endTime);
            messageQueryCondition.reset();
            if (StringUtils.isNotEmpty(key)) {
                messageQueryCondition.setKey(key);
            }
        } else {
            messageQueryCondition = parseParam(startTime, endTime, key, messageParam, append);
        }
        if (messageQueryCondition == null) {
            setResult(map, Result.getResult(Status.PARAM_ERROR));
            return view;
        }
        messageQueryCondition.setTopic(topic);
        // 消息查询
        Result<MessageData> result = messageService.queryMessage(messageQueryCondition, false);
        setResult(map, result);
        return view;
    }

    /**
     * 根据key搜索某个retry topic
     * 
     * @return
     * @throws Exception
     */
    @RequestMapping("/retry/search/key")
    public String retrySearchKey(UserInfo userInfo,
            HttpServletRequest request,
            HttpServletResponse response,
            @RequestParam("toCid") int cid,
            @RequestParam("toTopic") String topic,
            @RequestParam("keyStartTime") Long beginTime,
            @RequestParam("keyEndTime") Long endTime,
            @RequestParam(name = "msgKey") String msgKey,
            Map<String, Object> map) throws Exception {
        String view = viewModule() + "/retrySearchKey";
        Cluster cluster = clusterService.getMQClusterById(cid);
        if (endTime > System.currentTimeMillis()) {
            endTime = System.currentTimeMillis();
        }
        // 时间点
        if (beginTime == 0 || endTime == 0 || beginTime > endTime) {
            setResult(map, Result.getResult(Status.PARAM_ERROR));
        } else {
            msgKey = msgKey.trim();
            // 消息查询
            Result<List<DecodedMessage>> result = messageService.queryMessageByKey(cluster, topic, msgKey, beginTime,
                    endTime);
            setResult(map, result);
        }
        setResult(map, "deadTopic", CommonUtil.isDeadTopic(topic));
        return view;
    }

    /**
     * 重置broker搜索条件
     * 
     * @param brokerName
     * @param queueId
     * @param messageQueryCondition
     */
    private void resetBrokerAndQueueCondition(String brokerName, int queueId,
            MessageQueryCondition messageQueryCondition) {
        // broker和队列有可能每次都变，所以每次都需要重新赋值
        if (!brokerName.equals("all")) {
            messageQueryCondition.setBrokerName(brokerName);
        }
        if (queueId != -1 && queueId >= 0) {
            messageQueryCondition.setQueueId(queueId);
        }
    }

    /**
     * 消息重发审核
     * 
     * @param userInfo
     * @param tid
     * @param msgIds
     * @return
     * @throws Exception
     */
    @ResponseBody
    @RequestMapping("/resend")
    public Result<?> resend(UserInfo userInfo,
            @RequestParam("tid") int tid,
            @RequestParam("msgIds") String msgIds,
            @RequestParam("cid") int cid) throws Exception {
        // 检测
        String[] msgIdArray = msgIds.split(",");
        if (msgIdArray.length == 0) {
            return Result.getResult(Status.PARAM_ERROR);
        }
        if (!isOwner(userInfo, tid, cid)) {
            return Result.getResult(Status.PERMISSION_DENIED_ERROR);
        }
        Result<Topic> topicResult = topicService.queryTopic(tid);
        if (topicResult.isNotOK()) {
            return topicResult;
        }
        Topic topic = topicResult.getResult();
        Result<Consumer> consuemrResult = consumerService.queryById(cid);
        if (consuemrResult.isNotOK()) {
            return consuemrResult;
        }
        Consumer consumer = consuemrResult.getResult();
        // 校验是否在线
        Cluster cluster = clusterService.getMQClusterById(topic.getClusterId());
        Result<ConsumerConnection> connResult = consumerService.examineConsumerConnectionInfo(cluster, consumer);
        if (connResult.isNotOK()) {
            return Result.getResult(Status.NO_ONLINE);
        }
        Set<Connection> connSet = connResult.getResult().getConnectionSet();
        if (CollectionUtils.isEmpty(connSet)) {
            return Result.getResult(Status.NO_ONLINE);
        }
        if (isConsumeOrderly(cluster, connSet, consumer)) {
            return Result.getErrorResult("顺序消费者不支持重发消息");
        }

        // 构造审核记录
        Audit audit = new Audit();
        audit.setType(TypeEnum.RESEND_MESSAGE.getType());
        audit.setUid(userInfo.getUser().getId());
        // 构造消息记录
        List<AuditResendMessage> auditResendMessageList = new ArrayList<AuditResendMessage>();
        for (String msgId : msgIdArray) {
            AuditResendMessage auditResendMessage = new AuditResendMessage();
            auditResendMessage.setMsgId(msgId);
            auditResendMessage.setTid(tid);
            auditResendMessageList.add(auditResendMessage);
        }
        AuditResendMessageConsumer auditResendMessageConsumer = new AuditResendMessageConsumer();
        auditResendMessageConsumer.setConsumerId(cid);

        // 保存记录
        Result<?> result = auditService.saveAuditAndAuditResendMessage(audit, auditResendMessageList,
                auditResendMessageConsumer);
        // 发送提醒邮件
        if (result.isOK()) {
            String topicName = topic.getName();
            String link = mqCloudConfigHelper.getTopicConsumeHrefLink(topicName, consumer.getName());
            String tip = " topic:<b>" + topicName + "</b> 消费者:" + link + " 消息量:" + msgIdArray.length;
            alertService.sendAuditMail(userInfo.getUser(), TypeEnum.RESEND_MESSAGE, tip);
        }
        return Result.getWebResult(result);
    }

    /**
     * 是否是顺序消费
     */
    private boolean isConsumeOrderly(Cluster cluster, Set<Connection> connSet, Consumer consumer) {
        for (Connection connection : connSet) {
            Result<ConsumerRunningInfo> consumerRunningInfoResult = consumerService.getConsumerRunningInfo(cluster,
                    consumer, connection.getClientId());
            if (consumerRunningInfoResult.isNotOK()) {
                continue;
            }
            ConsumerRunningInfo consumerRunningInfo = consumerRunningInfoResult.getResult();
            if ("true".equals(consumerRunningInfo.getProperties().getProperty("PROP_CONSUMEORDERLY"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 定时消息取消
     *
     * @param userInfo
     * @param DelayCancelParam
     * @param map
     * @return
     * @throws Exception
     */
    @RequestMapping("/cancelWheelMsg")
    @ResponseBody
    public Result<?> cancelWheelMsg(UserInfo userInfo,
                                            @Valid DelayCancelParam delayCancelParam,
                                            Map<String, Object> map) throws Exception {
        //检查Topic是否存在
        Result<Topic> topicResult = delayCancelParam.getTopic() == null ?
                topicService.queryTopic(delayCancelParam.getTid()) : topicService.queryTopic(delayCancelParam.getTopic());
        if (topicResult.isNotOK()) {
            return Result.getResult(Status.PARAM_ERROR).setMessage("Topic不存在");
        }
        Topic topic = topicResult.getResult();
        Cluster cluster = clusterService.getMQClusterById(topic.getClusterId());
        List<String> uniqIdList = delayCancelParam.getUniqueIdList();
        List<MutableTriple<DecodedMessage, String, Long>> msgDetail = new ArrayList<>();
        // 校验消息ID是否合法
        for (String uniqId : uniqIdList) {
            try {
                Long beginTime = MessageClientIDSetter.getNearlyTimeFromID(uniqId).getTime() - 5 * 60 * 1000L;
                MutableTriple<DecodedMessage, String, Long> msg = new MutableTriple<>(null, uniqId, beginTime);
                msgDetail.add(msg);
            } catch (Exception e) {
                return Result.getResult(Status.INVALID_UNIQID).formatMessage(uniqId);
            }
        }
        // 校验消息是否重复
        Result<List<String>> existUniqIds = auditService.queryWheelCancelByUniqIdsAndTid(uniqIdList,
                topic.getId());
        if (existUniqIds.isNotOK()) {
            return existUniqIds;
        }
        if (existUniqIds.isNotEmpty()) {
            List<String> result = existUniqIds.getResult();
            return Result.getResult(Status.EXISTED_CANCEL_APPLY).formatMessage(Joiner.on(",").join(result));
        }
        // 校验该用户是否有相关权限
        boolean haveAuthor = userInfo.getUser().isAdmin()
                || mqCloudConfigHelper.checkApiAuditUserEmail(userInfo.getUser().getEmail());
        if (!haveAuthor) {
            Result<UserProducer> userProducer = userProducerService.findUserProducer(userInfo.getUser().getId(), topic.getId());
            if (userProducer.isNotOK()) {
                return Result.getResult(Status.DB_ERROR);
            }
            haveAuthor = StringUtils.isNotBlank(userProducer.getResult().getProducer());
        }
        if (!haveAuthor) {
            return Result.getResult(Status.PERMISSION_DENIED_ERROR);
        }
        for (MutableTriple<DecodedMessage, String, Long> detail : msgDetail) {
            // 校验消息是否存在
            Result<List<DecodedMessage>> result = messageService.queryMessageByKey(cluster, RMQ_SYS_WHEEL_TIMER,
                    detail.middle, detail.right, Long.MAX_VALUE, true);
            if (result.isEmpty()) {
                return Result.getResult(Status.INVALID_UNIQID).formatMessage(detail.middle);
            }
            // 校验消息是否是时间轮消息
            DecodedMessage decodedMessage = result.getResult().stream()
                    .sorted(Comparator.comparing(DecodedMessage::getStoreTimestamp).reversed())
                    .findFirst()
                    .get();
            long timerDeliverMs = decodedMessage.getTimerDeliverTime();
            if (timerDeliverMs == 0) {
                return Result.getResult(Status.NON_WHEEL_DELAY).formatMessage(detail.middle);
            }
            // 校验消息延时是否超出取消范围
            if (!userInfo.getUser().isAdmin()) {
                boolean isExpire = timerDeliverMs - System.currentTimeMillis() < AuditWheelMessageCancel.DEFAULT_EXPIRE_CANCEL_TIME;
                if (isExpire) {
                    return Result.getResult(Status.EXPIRED_UNIQID).formatMessage(detail.middle);
                }
            }
            detail.setLeft(decodedMessage);
        }
        // 构造审核记录
        Audit audit = new Audit();
        audit.setType(TypeEnum.CANCEL_WHEEL_MSG.getType());
        audit.setUid(userInfo.getUser().getId());
        // 构造重置对象
        List<AuditWheelMessageCancel> cancelList = new ArrayList<>();
        Date currentTime = new Date();
        for (MutableTriple<DecodedMessage, String, Long> mutableTriple : msgDetail) {
            AuditWheelMessageCancel auditWheelMessageCancel = new AuditWheelMessageCancel();
            auditWheelMessageCancel.setBrokerName(mutableTriple.getLeft().getBroker());
            auditWheelMessageCancel.setTid(topic.getId());
            auditWheelMessageCancel.setUniqueId(mutableTriple.getMiddle());
            auditWheelMessageCancel.setDeliverTime(mutableTriple.getLeft().getTimerDeliverTime());
            auditWheelMessageCancel.setUid(userInfo.getUser().getId());
            auditWheelMessageCancel.setCreateTime(currentTime);
            cancelList.add(auditWheelMessageCancel);
        }
        // 保存记录
        Result<?> result = auditService.saveAuditAndAuditWheelMessageCancels(audit, cancelList);
        if (result.isOK() && !mqCloudConfigHelper.checkApiAuditUserEmail(userInfo.getUser().getEmail())) {
            String tip = " topic:<b>" + topicResult.getResult().getName() + "</b> 待取消消息数量:" + cancelList.size();
            alertService.sendAuditMail(userInfo.getUser(), TypeEnum.getEnumByType(audit.getType()), tip);
        }
        return Result.getWebResult(result);
    }

    /**
     * 时间段消息导出
     */
    @ResponseBody
    @RequestMapping("/export")
    public Result<?> timespanMessageExport(UserInfo userInfo,
                                            @Valid TimespanMessageExportParam timespanMessageExportParam, Map<String, Object> map) throws Exception {
        // 合法性校验
        if (CommonUtil.isDeadTopic(timespanMessageExportParam.getTopic())) {
            Result<Consumer> consResult = consumerService.queryConsumerByName(timespanMessageExportParam.getTopic()
                    .substring(MixAll.DLQ_GROUP_TOPIC_PREFIX.length()));
            if (consResult.isNotOK()) {
                return consResult;
            }
        } else {
            Result<Topic> topicResult = topicService.queryTopic(timespanMessageExportParam.getTopic());
            if (topicResult.isNotOK()) {
                return topicResult;
            }
        }
        Audit audit = new Audit();
        audit.setType(TypeEnum.TIMESPAN_MESSAGE_EXPORT.getType());
        audit.setUid(userInfo.getUser().getId());
        AuditTimespanMessageExport auditTimespanMessageExport = new AuditTimespanMessageExport();
        BeanUtils.copyProperties(timespanMessageExportParam, auditTimespanMessageExport);
        // 保存记录
        Result<?> result = auditService.saveAuditAndAuditTimespanMessageExport(audit, auditTimespanMessageExport);
        if (result.isOK()) {
            StringBuilder tip = new StringBuilder();
            tip.append("topic:<b>");
            tip.append(auditTimespanMessageExport.getTopic());
            tip.append("</b>");
            alertService.sendAuditMail(userInfo.getUser(), TypeEnum.getEnumByType(audit.getType()), tip.toString());
        }
        return Result.getWebResult(result);
    }

    /**
     * 设置是否是消费者
     * 
     * @param userInfo
     * @param map
     * @param tid
     */
    private void setConsumer(UserInfo userInfo, Map<String, Object> map, int tid) {
        setResult(map, "consumer", isConsumer(userInfo, tid));
    }

    private int isConsumer(UserInfo userInfo, int tid) {
        if (userInfo.getUser().isAdmin()) {
            return 1;
        }
        Result<List<UserConsumer>> rst = userConsumerService.queryUserTopicConsumer(userInfo.getUser().getId(), tid);
        if (rst.isNotEmpty()) {
            return 1;
        }
        return 0;
    }

    private boolean isOwner(UserInfo userInfo, int tid, int cid) {
        if (userInfo.getUser().isAdmin()) {
            return true;
        }
        Result<List<UserConsumer>> rst = userConsumerService.queryUserConsumer(userInfo.getUser().getId(), tid, cid);
        return rst.isNotEmpty();
    }

    /**
     * 根据msgId导出消息
     */
    @ResponseBody
    @RequestMapping("/exportByMsgId")
    public Result<?> exportByMsgId(UserInfo userInfo,
                                   HttpServletRequest request,
                                   HttpServletResponse response,
                                   @RequestParam("topic") String topic,
                                   @RequestParam(name = "msgIds") String msgIds,
                                   @RequestParam(name = "byteBody", required = false) boolean byteBody,
                                   Map<String, Object> map) throws Exception {
        List<String> msgIdList = Arrays.stream(msgIds.split(","))
                .map(String::trim)
                .collect(Collectors.toList());
        if (CollectionUtils.isEmpty(msgIdList)) {
            return Result.getResult(Status.PARAM_ERROR);
        }
        return messageExportService.export(topic, msgIdList, byteBody);
    }

    /**
     * 根据msgId查询消息
     */
    @ResponseBody
    @RequestMapping("/queryByMsgId")
    public Result<?> queryByMsgId(UserInfo userInfo,
                                   HttpServletRequest request,
                                   HttpServletResponse response,
                                   @RequestParam("topic") String topic,
                                   @RequestParam(name = "msgIds") String msgIds,
                                   @RequestParam(name = "byteBody", required = false) boolean byteBody,
                                   Map<String, Object> map) throws Exception {
        List<String> msgIdList = Arrays.stream(msgIds.split(","))
                .map(String::trim)
                .collect(Collectors.toList());
        if (CollectionUtils.isEmpty(msgIdList)) {
            return Result.getResult(Status.PARAM_ERROR);
        }
        List<String> msgList = new ArrayList<>();
        Result<?> queryResult = messageExportService.queryByMsgIds(topic, msgIdList, byteBody, s -> {
            msgList.add(s);
        });
        if (queryResult.isNotOK()) {
            return queryResult;
        }
        return Result.getResult(msgList);
    }

    @Override
    public String viewModule() {
        return "message";
    }

}
