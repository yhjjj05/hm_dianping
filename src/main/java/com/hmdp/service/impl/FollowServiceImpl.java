package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.hmdp.common.Result;
import com.hmdp.pojo.dto.UserDTO;
import com.hmdp.pojo.entity.Follow;
import com.hmdp.pojo.entity.User;
import com.hmdp.mapper.FollowMapper;
import com.hmdp.service.IFollowService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.service.IUserService;
import com.hmdp.common.UserHolder;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class FollowServiceImpl extends ServiceImpl<FollowMapper, Follow> implements IFollowService {


    // 关注功能：
    // 1. 关注/取关：只写 tb_follow 一个数据源；关注幂等（先 count 判重，唯一索引兜并发）
    // 2. 是否关注：按 (user_id, follow_user_id) 查 tb_follow
    // 3. 共同关注：先取我的关注，再到对方的关注里筛交集，LIMIT 10
    // 4. 粉丝数/关注数：COUNT(*) 现算，不维护计数列，避免两处数据漂移
    // 5. 粉丝列表/关注列表：按 create_time 倒序取最近 50 条
    //
    // 关注流程（follow）：
    // 1. 取当前用户，先挡"关注自己"
    // 2. 关注分支：目标用户必须存在 → 已关注直接返回 → save 插入一行
    //    - 并发下另一请求先插入，唯一索引抛 DuplicateKeyException，同样按"已关注"返回
    // 3. 取关分支：不校验目标用户（对方已注销也要能取关），
    //    链式删除所有匹配行，顺带清理历史重复数据
    // 4. 关注关系到此结束，不再同步 Redis；Redis 只在发笔记时用于 feed 推送


    private final IUserService userService;

    /**
     * 粉丝/关注列表一次返回的最大条数
     */
    private static final int FOLLOW_LIST_MAX = 50;

    /**
     * 共同关注最多返回的人数
     */
    private static final int COMMON_FOLLOW_MAX = 10;


    /**
     * 关注/取关指定用户
     * 关注是幂等的：已关注直接返回成功，不重复插入
     */
    @Override
    public Result follow(Long followeeId, Boolean isFollow) {
        Long followerId = UserHolder.getUser().getId();

        // 1.不能关注自己
        if (followeeId.equals(followerId)) {
            return Result.fail("不能关注自己");
        }

        // 2.判断是关注还是取关
        if (isFollow) {
            // 3.目标用户必须存在，避免留下指向空用户的孤儿行
            if (userService.getById(followeeId) == null) {
                return Result.fail("目标用户不存在");
            }

            // 4.已关注直接返回：关注接口可能被重复触发（连点、失败重试），
            // 不加这层判断会插入重复行，将来按 COUNT 统计粉丝数就会翻倍
            boolean alreadyFollowed = query()
                    .eq("user_id", followerId)
                    .eq("follow_user_id", followeeId)
                    .count() > 0;

            if (alreadyFollowed) {
                return Result.ok();
            }

            // 5.新增数据：user_id 存关注者，follow_user_id 存被关注者
            Follow follow = new Follow();
            follow.setUserId(followerId);
            follow.setFollowUserId(followeeId);

            try {
                if (!save(follow)) {
                    return Result.fail("关注失败，请稍后重试");
                }
            } catch (DuplicateKeyException e) {
                // 并发下另一个请求已经插入成功，唯一索引拦下了本次插入，按"已关注"处理
                return Result.ok();
            }
        } else {
            // 6.取关不校验目标用户：即使对方已不存在，也要能清掉自己的关注记录
            // 链式删除会删掉所有匹配行，历史重复数据在这里被顺手清理
            update().eq("user_id", followerId)
                    .eq("follow_user_id", followeeId)
                    .remove();
        }

        return Result.ok();
    }


    /**
     * 查询当前登录用户是否关注了指定用户
     */
    @Override
    public Result isFollow(Long followeeId) {
        Long followerId = UserHolder.getUser().getId();

        Integer count = query()
                .eq("user_id", followerId)
                .eq("follow_user_id", followeeId)
                .count();

        return Result.ok(count > 0);
    }


    /**
     * 查询当前登录用户与指定用户的共同关注
     * 只认 tb_follow 这一个数据源：先取我的关注，再到对方的关注里求交集
     */
    @Override
    public Result followCommons(Long otherUserId) {
        // 1.获取当前用户id
        Long followerId = UserHolder.getUser().getId();

        // 2.我的关注：user_id = 我 的行，follow_user_id 是我关注的人
        List<Long> myFolloweeIds = query()
                .eq("user_id", followerId)
                .list()
                .stream()
                .map(Follow::getFollowUserId)
                .collect(Collectors.toList());

        if (myFolloweeIds.isEmpty()) {
            return Result.ok(Collections.emptyList());
        }

        // 3.在对方关注的人里筛出与我的重合部分，最多取 COMMON_FOLLOW_MAX 个
        // 两次查询都命中唯一索引 uk_user_follow(user_id, follow_user_id)
        List<Long> commonFolloweeIds = query()
                .eq("user_id", otherUserId)
                .in("follow_user_id", myFolloweeIds)
                .last("limit " + COMMON_FOLLOW_MAX)
                .list()
                .stream()
                .map(Follow::getFollowUserId)
                .collect(Collectors.toList());

        if (commonFolloweeIds.isEmpty()) {
            return Result.ok(Collections.emptyList());
        }

        // 4.查询用户公开信息
        List<UserDTO> commonFollowees = userService.listByIds(commonFolloweeIds)
                .stream()
                .map(user -> BeanUtil.copyProperties(user, UserDTO.class))
                .collect(Collectors.toList());

        return Result.ok(commonFollowees);
    }


    /**
     * 查询指定用户的粉丝数和关注数
     */
    @Override
    public Result counts(Long userId) {
        if (userId == null) {
            return Result.fail("用户 id 不能为空");
        }

        Map<String, Object> counts = new HashMap<>(2);

        // 粉丝：关注了我的人 → follow_user_id = 我
        counts.put("followers", query().eq("follow_user_id", userId).count());

        // 关注数：我关注的人 → user_id = 我
        counts.put("followee", query().eq("user_id", userId).count());

        return Result.ok(counts);
    }


    /**
     * 查询指定用户的粉丝列表
     */
    @Override
    public Result followers(Long userId) {
        List<Long> followerIds = query()
                .eq("follow_user_id", userId)
                .orderByDesc("create_time")
                .last("LIMIT " + FOLLOW_LIST_MAX)
                .list()
                .stream()
                .map(Follow::getUserId)
                .distinct()
                .collect(Collectors.toList());

        return Result.ok(toUserListInOrder(followerIds));
    }


    /**
     * 查询指定用户的关注列表
     */
    @Override
    public Result followees(Long userId) {
        List<Long> followeeIds = query()
                .eq("user_id", userId)
                .orderByDesc("create_time")
                .last("LIMIT " + FOLLOW_LIST_MAX)
                .list()
                .stream()
                .map(Follow::getFollowUserId)
                .distinct()
                .collect(Collectors.toList());

        return Result.ok(toUserListInOrder(followeeIds));
    }


    /**
     * 按给定顺序把用户 id 转成公开信息（id/昵称/头像），跳过已不存在的用户
     */
    private List<UserDTO> toUserListInOrder(List<Long> userIds) {
        if (userIds.isEmpty()) {
            return Collections.emptyList();
        }

        Map<Long, User> userMap = userService.listByIds(userIds).stream()
                .collect(Collectors.toMap(User::getId, user -> user));

        return userIds.stream()
                .map(userMap::get)
                .filter(Objects::nonNull)
                .map(user -> BeanUtil.copyProperties(user, UserDTO.class))
                .collect(Collectors.toList());
    }
}

























