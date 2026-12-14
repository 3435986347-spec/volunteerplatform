package com.hengde.donate.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengde.donate.entity.MallGoodsReview;

/**
 * MallGoodsReview Mapper。
 *
 * @author hengde
 */
public interface MallGoodsReviewMapper extends BaseMapper<MallGoodsReview> {
    /** 下架不释放订单唯一键，仍属于已评价订单。 */
    @org.apache.ibatis.annotations.Select("<script>SELECT order_id FROM mall_goods_review WHERE order_id IN "
            + "<foreach collection='ids' item='id' open='(' close=')' separator=','>#{id}</foreach></script>")
    java.util.Set<Long> reviewedOrderIds(@org.apache.ibatis.annotations.Param("ids") java.util.List<Long> ids);
}
