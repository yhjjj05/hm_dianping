package com.hmdp.pojo.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

@Data
public class UserDTO {
    private Long id;

    private String nickName;

    private String icon;

    /** 是否已设置登录密码，仅 /user/me 返回，用于前端显示「已设置/未设置」；其他接口不输出 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean hasPassword;
}
