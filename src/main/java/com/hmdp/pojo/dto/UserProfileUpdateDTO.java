package com.hmdp.pojo.dto;

import lombok.Data;

import java.time.LocalDate;

/**
 * 编辑资料请求参数：只更新非 null 的字段
 */
@Data
public class UserProfileUpdateDTO {
    private String nickName;
    private String icon;
    private String introduce;
    private String city;
    private Boolean gender;
    private LocalDate birthday;
}
