package com.hmdp.service;

import com.hmdp.dto.UserDTO;
import com.hmdp.entity.Follow;
import com.baomidou.mybatisplus.extension.service.IService;
import org.springframework.web.bind.annotation.PathVariable;

import java.util.List;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author Opaul
 * @since 2021-12-22
 */
public interface IFollowService extends IService<Follow> {
    void follow(Long followUserId,Long userId);

    void unfollow(Long followUserId,Long userId);

    Boolean isFollowed(Long followUserId, Long userId);

    List<UserDTO> getCommonFollow(Long followUserId, Long userId);

    void fansAdd(Long id, Long userId);

    void fansRem(Long id, Long userId);
}
