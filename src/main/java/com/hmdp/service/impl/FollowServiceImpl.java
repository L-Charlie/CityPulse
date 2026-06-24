package com.hmdp.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.Follow;
import com.hmdp.entity.User;
import com.hmdp.mapper.FollowMapper;
import com.hmdp.service.IFollowService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.service.IUserService;
import com.hmdp.utils.RedisUtils;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static com.hmdp.utils.RedisConstants.FANS_BLOGER_KEY;
import static com.hmdp.utils.RedisConstants.USER_FOLLOWED_KEY;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class FollowServiceImpl extends ServiceImpl<FollowMapper, Follow> implements IFollowService {

    @Resource
    RedisUtils redisUtils;
    @Resource
    IUserService userService;

    /*
    Param
    followUser是要关注的人
    user是当前的用户
    * */
    @Override
    public void follow(Long followUserId,Long userId) {
        String followKey = USER_FOLLOWED_KEY+userId;
        Follow follow = new Follow();
        follow.setUserId(userId);
        follow.setFollowUserId(followUserId);

        /*todo 这个liked可以改成ZSet的通用*/
        redisUtils.likedRedisSadd(followKey,followUserId);

        save(follow);
    }

    @Override
    public void unfollow(Long followUserId, Long userId) {
        String followKey = USER_FOLLOWED_KEY+userId;
        redisUtils.likedRedisSrem(followKey,followUserId);
        remove(new QueryWrapper<Follow>().eq("user_id", userId).eq("follow_user_id", followUserId));
    }

    @Override
    public Boolean isFollowed(Long followUserId, Long userId) {
        return exists(new QueryWrapper<Follow>().eq("user_id", userId).eq("follow_user_id", followUserId));
    }

    @Override
    public List<UserDTO> getCommonFollow(Long followUserId, Long userId) {
        String followKey = USER_FOLLOWED_KEY+userId;
        String blogFollowKey = USER_FOLLOWED_KEY+followUserId;
        Set<String> theCommon = redisUtils.getRedisCommonMembers(followKey, blogFollowKey);

        return userService.getListByIds(theCommon);
    }

    @Override
    public void fansAdd(Long id, Long userId) {
        String fansKey = FANS_BLOGER_KEY+id;
        redisUtils.likedRedisSadd(fansKey,userId);
    }

    @Override
    public void fansRem(Long id, Long userId) {
        String fansKey = FANS_BLOGER_KEY+id;
        redisUtils.likedRedisSrem(fansKey,userId);
    }


}
