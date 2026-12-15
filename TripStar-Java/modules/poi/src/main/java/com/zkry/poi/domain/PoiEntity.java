package com.zkry.poi.domain;

import com.baomidou.mybatisplus.annotation.TableName;
import com.zkry.common.mybatis.domain.BaseEntity;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 旅游 POI 实体（景点 / 酒店 / 餐厅 / 活水知识库多业态），对应 t_poi 表。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_poi")
public class PoiEntity extends BaseEntity {

    private String amapPoiId;

    private String city;

    private String name;

    /**
     * 分类：ATTRACTION / HOTEL / RESTAURANT。
     */
    private String category;

    private String address;

    private BigDecimal longitude;

    private BigDecimal latitude;

    private BigDecimal rating;

    private String openTime;

    /**
     * 是否室内场所：1 室内，0 户外。
     */
    private Integer isIndoor;

    /**
     * 建议游览分钟数。
     */
    private Integer suggestedDuration;

    /**
     * 参考价格（元）。
     */
    private BigDecimal refPrice;

    private String tags;

    private String imageUrl;

    private String description;

    /** 细分业态：scenic | museum | nightlife | cafe | local_food | snack | experience | hotel_chain | hotel_boutique */
    private String subCategory;

    /** 氛围/调性标签（逗号分隔），如 "微醺,爵士,适合聊天,复古" */
    private String vibeTags;

    /** 适宜人群标签（逗号分隔），如 "情侣,年轻人,亲子,长辈友好" */
    private String audienceTags;

    /** 最佳游览/消费时段（逗号分隔），如 "late_night,evening" */
    private String bestTimeSlots;

    /** 一句话推荐理由/必点/亮点 */
    private String highlights;

    /** 避坑提示（如 "周末需提前订座" / "周一闭馆"） */
    private String avoidTips;

    /** 综合口碑热度分（0~100，随隐式反馈与复核动态演化） */
    private BigDecimal popularityScore;

    /** 用户采纳/收藏次数 */
    private Integer feedbackAccept;

    /** 用户跳过/替换/删除次数 */
    private Integer feedbackReject;

    /** 数据来源：seed | amap | web_search | user_import */
    private String sourceType;

    /** 最近一次高德实体核验时间 */
    private LocalDateTime verifiedAt;

    /** 知识库保鲜截止时间（按业态分层 TTL） */
    private LocalDateTime expireAt;

    /**
     * 状态：1 上架，0 下架。
     */
    private Integer status;
}
