package com.cityPulse.controller;


import com.cityPulse.dto.Result;
import com.cityPulse.dto.UserDTO;
import com.cityPulse.service.IFollowService;
import com.cityPulse.utils.UserHolder;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;

import java.util.List;

/**
 * <p>
 *  前端控制器
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@RestController
@RequestMapping("/follow")
public class FollowController {

    @Resource
    private IFollowService followService;

    //关注取关功能
    @PutMapping("/{id}/isFollowed")
    public Result followOrNot(@PathVariable Long id, @RequestParam Boolean isFollowed){
        Long userId = UserHolder.getUser().getId();

        //用户点击关注
        if(isFollowed){
            followService.follow(id,userId);
            followService.fansAdd(id,userId);
        }else {
            followService.unfollow(id,userId);
            followService.fansRem(id,userId);
        }

        return Result.ok(!isFollowed);
    }

    //判断是否关注
    @GetMapping("or/not/{id}")
    public Result isFollowed(@PathVariable Long id){
        Long userId = UserHolder.getUser().getId();
        return Result.ok(followService.isFollowed(id,userId));
    }

    //实现共同关注
    @GetMapping("/common/{id}")
    public Result getCommonFollow(@PathVariable Long id){
        Long userId = UserHolder.getUser().getId();

        List<UserDTO> commonFollow=followService.getCommonFollow(id,userId);

        return Result.ok(commonFollow);
    }
}
