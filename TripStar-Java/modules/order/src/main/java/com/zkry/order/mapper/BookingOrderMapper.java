package com.zkry.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zkry.order.domain.BookingOrderEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface BookingOrderMapper extends BaseMapper<BookingOrderEntity> {
}
