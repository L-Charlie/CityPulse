package com.hmdp.controller;


import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hmdp.dto.Result;
import com.hmdp.dto.ScrollResult;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.Blog;
import com.hmdp.entity.User;
import com.hmdp.service.IBlogService;
import com.hmdp.service.IUserService;
import com.hmdp.utils.RedisConstants;
import com.hmdp.utils.RedisUtils;
import com.hmdp.utils.SystemConstants;
import com.hmdp.utils.UserHolder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import java.util.List;

/**
 * <p>
 * 前端控制器
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@RestController
@RequestMapping("/blog")
public class BlogController {

    @Resource
    private IBlogService blogService;
    @Resource
    private IUserService userService;

    @PostMapping
    public Result saveBlog(@RequestBody Blog blog) {
        // 获取登录用户
        UserDTO user = UserHolder.getUser();
        blog.setUserId(user.getId());
        // 保存探店博文
        blogService.save(blog);
        //推送给粉丝，但是关注列表是在个人那里存储的
        Long blogId = blog.getId();
        blogService.pushBlogToFans(user.getId(),blogId);

        // 返回id
        return Result.ok(blog.getId());
    }

    /*显示点赞前top5的用户头像和昵称，点赞状态等信息
     * 1.查询blog表，获取点赞数量
     * 2.查询redis，获取点赞用户id集合
     * 3.根据用户id集合查询用户表，获取TOP5用户头像和昵称等信息
    * */
    @GetMapping("/likes/{id}")
    public Result queryBlogLikes(@PathVariable("id") Long id) {

        return Result.ok(blogService.queryAllLiked(id,5));
    }

    @PutMapping("/like/{id}")
    public Result likeBlog(@PathVariable("id") Long id) {
        //用redis的set集合保存点赞用户id，key为blog:liked:blogId
        Long userId = UserHolder.getUser().getId();
        String likeKey = RedisConstants.BLOG_LIKED_KEY + id;

        return Result.ok(blogService.userLikedBlog(id,userId, likeKey));
    }

    @GetMapping("/of/me")
    public Result queryMyBlog(@RequestParam(value = "current", defaultValue = "1") Integer current) {
        // 获取登录用户
        UserDTO user = UserHolder.getUser();
        // 根据用户查询
        Page<Blog> page = blogService.query()
                .eq("user_id", user.getId()).page(new Page<>(current, SystemConstants.MAX_PAGE_SIZE));
        // 获取当前页数据
        List<Blog> records = page.getRecords();
        return Result.ok(records);
    }

    @GetMapping("/hot")
    public Result queryHotBlog(@RequestParam(value = "current", defaultValue = "1") Integer current) {
        //Long userId = UserHolder.getUser().getId();
        // 根据用户查询
        Page<Blog> page = blogService.query()
                .orderByDesc("liked")
                .page(new Page<>(current, SystemConstants.MAX_PAGE_SIZE));
        // 获取当前页数据
        List<Blog> records = page.getRecords();
        // 查询用户 + 点赞状态
        records.forEach(blog -> {
            Long authorId = blog.getUserId();
            User user = userService.getById(authorId);
            blog.setName(user.getNickName());
            blog.setIcon(user.getIcon());
            /* 等登录做完
            // 设置当前用户是否已点赞
            String likeKey = RedisConstants.BLOG_LIKED_KEY + blog.getId();
            blog.setIsLike(redisUtils.likedRedisSismember(likeKey, userId));
            * */
        });
        return Result.ok(records);
    }

    @GetMapping("/{id}")
    public Result queryBlogById(@PathVariable("id") Long id) {
        Blog blog = blogService.queryBlogById(id);
        if (blog == null) {
            return Result.fail("笔记不存在");
        }
        return Result.ok(blog);
    }

    @GetMapping("/of/follow")
    public ScrollResult queryFollowBlogs(@RequestParam(defaultValue = "0") Long lastId,
                                         @RequestParam(defaultValue = "0") Integer offset) {

        return blogService.getPushBlog(lastId,offset);
    }
}
