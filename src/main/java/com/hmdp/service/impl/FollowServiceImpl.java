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
import com.hmdp.common.constant.RedisConstants;
import com.hmdp.common.UserHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class FollowServiceImpl extends ServiceImpl<FollowMapper, Follow> implements IFollowService {

    private final IUserService userService;

    private final StringRedisTemplate stringRedisTemplate;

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

            // 6.Redis 只是共同关注的加速结构，DB 已写入成功，集合失败不影响关注结果，记日志即可
            try {
                stringRedisTemplate.opsForSet()
                        .add(RedisConstants.FOLLOWS_KEY + followerId, followeeId.toString());
            } catch (Exception e) {
                log.error("关注成功但写入 Redis 集合失败，followerId={}, followeeId={}", followerId, followeeId, e);
            }
        } else {
            // 7.取关不校验目标用户：即使对方已不存在，也要能清掉自己的关注记录
            // 链式删除会删掉所有匹配行，历史重复数据在这里被顺手清理
            update().eq("user_id", followerId)
                    .eq("follow_user_id", followeeId)
                    .remove();

            // 8.无条件清理集合：SREM 幂等，DB 删 0 行（本来就没关注）时也要清掉残留，
            // 这是"DB 已无、Redis 仍留"唯一的自愈路径
            try {
                stringRedisTemplate.opsForSet()
                        .remove(RedisConstants.FOLLOWS_KEY + followerId, followeeId.toString());
            } catch (Exception e) {
                log.error("取关后清理 Redis 集合失败，followerId={}, followeeId={}", followerId, followeeId, e);
            }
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
     */
    @Override
    public Result followCommons(Long otherUserId) {
        // 1.获取当前用户id（交集的一方）
        Long followerId = UserHolder.getUser().getId();

        // 2.对方用户不存在时直接返回空，避免伪造 id 每次回源查 tb_follow（缓存穿透）
        if (userService.getById(otherUserId) == null) {
            return Result.ok(Collections.emptyList());
        }

        // 3.确保两边集合存在：集合是 tb_follow 的派生数据，key 丢失时先重建，
        // 否则 SINTER 会把缺失当成空集合，直接返回"没有共同关注"
        ensureFollowsSet(followerId);
        ensureFollowsSet(otherUserId);

        // 4.求交集：两个集合里存的都是各自的 followeeId
        Set<String> intersect = stringRedisTemplate.opsForSet()
                .intersect(RedisConstants.FOLLOWS_KEY + followerId, RedisConstants.FOLLOWS_KEY + otherUserId);

        if (intersect == null || intersect.isEmpty()) {
            return Result.ok(Collections.emptyList());
        }

        // 5.解析出共同的 followeeId，最多取 COMMON_FOLLOW_MAX 个再查库
        List<Long> commonFolloweeIds = intersect.stream()
                .map(Long::valueOf)
                .limit(COMMON_FOLLOW_MAX)
                .collect(Collectors.toList());

        // 6.查询用户
        List<UserDTO> commonFollowees = userService.listByIds(commonFolloweeIds)
                .stream()
                .map(user -> BeanUtil.copyProperties(user, UserDTO.class))
                .collect(Collectors.toList());

        return Result.ok(commonFollowees);
    }

    /**
     * 确保 follows:{userId} 集合存在：key 缺失时从 tb_follow 重建
     */
    private void ensureFollowsSet(Long userId) {
        String key = RedisConstants.FOLLOWS_KEY + userId;

        if (stringRedisTemplate.hasKey(key)) {
            return;
        }

        List<String> followeeIds = query()
                .eq("user_id", userId)
                .list()
                .stream()
                .map(Follow::getFollowUserId)
                .distinct()
                .map(String::valueOf)
                .collect(Collectors.toList());

        // 谁都没关注时集合本来就是空的，不写空集合，下次访问还会再查一次 DB
        if (followeeIds.isEmpty()) {
            return;
        }

        // new String[0]告诉方法"请返回 String[]"
        // 长度是0，因为它的内容根本用不上
        stringRedisTemplate.opsForSet().add(key, followeeIds.toArray(new String[0]));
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

























