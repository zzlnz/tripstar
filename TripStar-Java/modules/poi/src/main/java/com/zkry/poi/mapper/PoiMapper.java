package com.zkry.poi.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.zkry.poi.domain.PoiEntity;
import com.zkry.poi.dto.PoiDtos.CityStatVO;
import com.zkry.poi.dto.PoiDtos.PoiSearchQuery;
import com.zkry.poi.dto.PoiDtos.PoiSummaryVO;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface PoiMapper extends BaseMapper<PoiEntity> {

    /**
     * 自定义联表动态条件分页查询：聚合每个 POI 的最低票价/房价与剩余库存。
     */
    IPage<PoiSummaryVO> selectPoiPage(IPage<PoiSummaryVO> page, @Param("q") PoiSearchQuery query);

    /**
     * 城市维度 POI 数量统计。
     */
    List<CityStatVO> selectCityStats();
}
