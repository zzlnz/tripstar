package com.zkry.identity.domain;

import com.baomidou.mybatisplus.annotation.TableName;
import com.zkry.common.mybatis.domain.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 系统用户实体（对应 t_user 表）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_user")
public class User extends BaseEntity {

    private String username;

    private String passwordHash;

    private String nickname;

    /**
     * 角色编码：USER（普通游客）/ ADMIN（系统管理员）。
     */
    private String role;

    private String phone;

    /**
     * 账号状态：1 正常，0 禁用。
     */
    private Integer status;
}
