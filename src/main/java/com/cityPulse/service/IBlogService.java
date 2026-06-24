package com.cityPulse.service;

import com.cityPulse.dto.ScrollResult;
import com.cityPulse.dto.UserDTO;
import com.cityPulse.entity.Blog;
import com.baomidou.mybatisplus.extension.service.IService;

import java.util.List;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IBlogService extends IService<Blog> {

    Blog userLikedBlog(Long id, Long userId, String likeKey);
    Blog queryBlogById(Long id);
    List<UserDTO> queryAllLiked(Long id,Integer num);

    void pushBlogToFans(Long authorId, Long blogId);

    ScrollResult getPushBlog(Long lastId, Integer offset);
}
