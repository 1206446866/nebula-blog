package com.nebula.common.security;

import org.springframework.security.core.userdetails.UserDetails;

/**
 * 登录用户接口
 */
public interface LoginUser extends UserDetails {

    /**
     * 用户ID
     */
    Long getUserId();

    /** 返回服务端已验证的会话标识。未关联会话时为空。 */
    default String getSessionId() {
        return null;
    }

}
