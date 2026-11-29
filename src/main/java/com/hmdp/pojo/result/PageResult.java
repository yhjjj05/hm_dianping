package com.hmdp.pojo.result;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 分页返回体：当前页数据 + 是否还有下一页。
 * 附近店铺拿不到总数（GEOSEARCH 不返回 total），所以只给 hasMore，
 * 前端据此决定触底后还要不要继续请求下一页。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PageResult<T> {
    private List<T> list;
    private Boolean hasMore;
}
