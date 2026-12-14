package com.sohu.tv.mq.cloud.dao;

import com.sohu.tv.mq.cloud.bo.Proxy;
import org.apache.ibatis.annotations.*;

import java.util.Date;
import java.util.List;

/**
 * ProxyDao
 *
 * @author yongfeigao
 * @date 2023年05月25日
 */
public interface ProxyDao {
    /**
     * 查询
     *
     * @return
     */
    @Select("select * from proxy where cid = #{cid}")
    public List<Proxy> selectByClusterId(@Param("cid") int cid);

    /**
     * 查询
     */
    @Select("select * from proxy where cid = #{cid} and `status` = 0")
    public List<Proxy> selectOKByClusterId(@Param("cid") int cid);

    /**
     * 查询全部
     *
     * @return
     */
    @Select("select * from proxy")
    public List<Proxy> selectAll();

    /**
     * 插入
     *
     * @param notice
     */
    @Insert("<script>insert into proxy(cid,addr"
            + "<if test=\"px.baseDir != null\">,base_dir</if> "
            + "<if test=\"px.config != null\">,config</if> "
            + ") values(#{px.cid},#{px.addr}"
            + "<if test=\"px.baseDir != null\">,#{px.baseDir}</if> "
            + "<if test=\"px.config != null\">,#{px.config}</if> "
            + ")</script>")
    public Integer insert(@Param("px") Proxy proxy);

    /**
     * 更新
     *
     * @param notice
     */
    @Update("update proxy set check_status = #{checkStatus}, check_time = now()  where cid = #{cid} and addr = #{addr}")
    public Integer update(@Param("cid") int cid, @Param("addr") String addr, @Param("checkStatus") int checkStatus);

    /**
     * 保存当前MQCloud实例的检测结果。
     *
     * 同一集群、Proxy地址和实例标识只保留一条记录；重复检测时更新状态和检测时间。
     *
     * @param cid 集群ID
     * @param addr Proxy地址
     * @param instanceId MQCloud实例标识
     * @param checkStatus 检测状态
     * @return 受影响的记录数
     */
    @Insert("insert into proxy_check(cid, addr, instance_id, check_status, check_time) "
            + "values(#{cid}, #{addr}, #{instanceId}, #{checkStatus}, now()) "
            + "on duplicate key update check_status=values(check_status), check_time=values(check_time)")
    public Integer saveCheck(@Param("cid") int cid, @Param("addr") String addr,
                             @Param("instanceId") String instanceId, @Param("checkStatus") int checkStatus);

    /**
     * 统计有效期内指定状态的检测实例数，按实例标识去重
     *
     * @param cid 集群ID
     * @param addr Proxy地址
     * @param checkStatus 检测状态
     * @param validTime 检测结果有效期的起始时间
     * @return 符合条件的MQCloud实例数
     */
    @Select("select count(distinct instance_id) from proxy_check where cid = #{cid} and addr = #{addr} "
            + "and check_status = #{checkStatus} and check_time >= #{validTime}")
    public Integer countCheck(@Param("cid") int cid, @Param("addr") String addr,
                              @Param("checkStatus") int checkStatus, @Param("validTime") Date validTime);

    /**
     * 删除Proxy对应的全部实例检测记录
     *
     * @param cid 集群ID
     * @param addr Proxy地址
     * @return 受影响的记录数
     */
    @Delete("delete from proxy_check where cid = #{cid} and addr = #{addr}")
    public Integer deleteCheck(@Param("cid") int cid, @Param("addr") String addr);

    /**
     * 更新
     */
    @Update("update proxy set status = #{status} where cid = #{cid} and addr = #{addr}")
    public Integer updateStatus(@Param("cid") int cid, @Param("addr") String addr, @Param("status") int status);

    /**
     * 删除
     *
     * @param notice
     */
    @Delete("delete from proxy where cid=#{cid} and addr=#{addr}")
    public Integer delete(@Param("cid") int cid, @Param("addr") String addr);

    /**
     * 根据addr查询
     */
    @Select("select * from proxy where addr = #{addr}")
    public Proxy selectByAddr(@Param("addr") String addr);
}
