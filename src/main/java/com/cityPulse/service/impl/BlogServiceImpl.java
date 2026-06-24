package com.cityPulse.service.impl;

import com.cityPulse.dto.ScrollResult;
import com.cityPulse.dto.UserDTO;
import com.cityPulse.entity.Blog;
import com.cityPulse.entity.User;
import com.cityPulse.mapper.BlogMapper;
import com.cityPulse.service.IBlogService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.cityPulse.service.IUserService;
import com.cityPulse.utils.RedisUtils;
import com.cityPulse.utils.UserHolder;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.cityPulse.utils.RedisConstants.*;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class BlogServiceImpl extends ServiceImpl<BlogMapper, Blog> implements IBlogService {

    @Resource
    private RedisUtils redisUtils;

    @Resource
    private IUserService userService;

    @Override
    public Blog userLikedBlog(Long id,Long userId, String likeKey) {
        boolean isLiked = redisUtils.likedRedisSismember(likeKey, userId);

        if (isLiked) {
            this.update().setSql("liked = liked - 1").eq("id", id).update();
            redisUtils.likedRedisSrem(likeKey, userId);
        } else {
            this.update().setSql("liked = liked + 1").eq("id", id).update();
            redisUtils.likedRedisSadd(likeKey, userId);
        }

        Blog blog = queryBlogById(id);
        blog.setIsLike(!isLiked);  // 取反：原来的状态已脏，最终状态 = 原状态取反
        blog.setLiked(redisUtils.likedRedisScard(likeKey).intValue());
        return blog;
    }

    @Override
    public Blog queryBlogById(Long id) {
        Blog blog = this.getById(id);
        if (blog == null) {
            return null;
        }
        // 查询用户
        Long userId = blog.getUserId();
        User user = userService.getById(userId);
        blog.setName(user.getNickName());
        blog.setIcon(user.getIcon());
        return blog;
    }

    @Override
    public List<UserDTO> queryAllLiked(Long id,Integer num) {
        String likeKey = BLOG_LIKED_KEY + id;
        Set<String> strings = redisUtils.likedRedisMembers(likeKey,num);

        return userService.getListByIds(strings);
    }

    @Override
    public void pushBlogToFans(Long id, Long blogId) {
        String fansKey = FANS_BLOGER_KEY+id;
        //取出所有粉丝
        Set<String> strings = redisUtils.likedRedisMembers(fansKey, 0);

        /*todo:后续异步推送
        * */
        for (String s : strings) {
            String feedKey = FEED_KEY+s;
            redisUtils.likedRedisSadd(feedKey,blogId);
        }
    }

    @Override
    public ScrollResult getPushBlog(Long lastId, Integer offset) {
        String feedKey = FEED_KEY + UserHolder.getUser().getId();
        Set<ZSetOperations.TypedTuple<String>> pushMembers = redisUtils.getRedisPushMembers(feedKey,lastId,offset);

        Long mintime=lastId;
        for (ZSetOperations.TypedTuple<String> t : pushMembers) {
            if (t.getScore().longValue()<mintime){
                mintime=t.getScore().longValue();
            }
        }

        Long finalMintime = mintime;
        long boundaryCount = pushMembers.stream()
                .filter(t -> t.getScore().longValue() == finalMintime)
                .count();

        if(Objects.equals(mintime, lastId)){
            offset+=pushMembers.size();
        }else if (Objects.equals(boundaryCount, (long) pushMembers.size())) {
            offset = (int) boundaryCount;
        } else {
            offset = 0;
        }

        List<Long> pushBlogId = pushMembers.stream()
                .map(t -> Long.valueOf(Objects.requireNonNull(t.getValue())))
                .collect(Collectors.toList());
        //保序
        Map<Long, Blog> blogMap = listByIds(pushBlogId).stream()
                .collect(Collectors.toMap(Blog::getId, Function.identity()));


        ScrollResult scrollResult = new ScrollResult();
        scrollResult.setList(pushBlogId.stream()
                .map(blogMap::get)
                .collect(Collectors.toList()));
        scrollResult.setMinTime(mintime);

        scrollResult.setOffset(offset);

        return scrollResult;
    }
}
