package com.hmdp.controller;


import com.hmdp.dto.LoginFormDTO;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.User;
import com.hmdp.entity.UserInfo;
import com.hmdp.service.IUserInfoService;
import com.hmdp.service.IUserService;
import com.hmdp.utils.RedisUtils;
import com.hmdp.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import static com.hmdp.utils.RedisConstants.LOGIN_USER_KEY;
import static com.hmdp.utils.RedisConstants.LOGIN_USER_TTL;

import javax.annotation.Resource;
import java.util.UUID;

/**
 * <p>
 * 前端控制器
 * </p>
 *
 * @author opaul
 * @since 2021-12-22
 */
@Slf4j
@RestController
@RequestMapping("/user")
public class UserController {

    @Resource
    private IUserService userService;

    @Resource
    private IUserInfoService userInfoService;

    @Resource
    private RedisUtils redisUtils;

    /**
     * 发送手机验证码
     */
    @PostMapping("code")
    public Result sendCode(@RequestParam("phone") String phone) {
        // TODO 发送短信验证码并保存验证码
        //发送并获得短信验证码
        String code= "123456";
        //在redis里存短信验证码


        return Result.ok(code);
    }

    /**
     * 登录功能
     * @param loginForm 登录参数，包含手机号、验证码；或者手机号、密码
     */
    @PostMapping("/login")
    public Result login(@RequestBody LoginFormDTO loginForm){
        // 1. 校验凭据
        Result r = userService.isLogin(loginForm);
        if (!r.getSuccess()) {
            return r;  // 透传错误信息："验证码错误"/"密码错误"/"手机号未注册"
        }

        // 2. 签发 token
        User user = (User) r.getData();
        String token = UUID.randomUUID().toString();

        // 3. 组装 UserDTO 存入 Redis（key=token，value=用户信息）
        UserDTO userDTO = new UserDTO();
        userDTO.setId(user.getId());
        userDTO.setNickName(user.getNickName());
        userDTO.setIcon(user.getIcon());
        redisUtils.set(LOGIN_USER_KEY + token, userDTO, LOGIN_USER_TTL);

        // 4. 存入 ThreadLocal（兼容已有代码）
        UserHolder.saveUser(userDTO);

        // 5. 签到
        userService.sign();

        // 6. 返回 token
        return Result.ok(token);
    }

    /**
     * 登出功能
     * @return 无
     */
    @PostMapping("/logout")
    public Result logout(@RequestHeader("Authorization") String token){
        // 删掉 Redis 中的 token
        redisUtils.delete(LOGIN_USER_KEY + token);
        // 清除 ThreadLocal
        UserHolder.removeUser();
        return Result.ok();
    }

    @GetMapping("/me")
    public Result me(){
        Long id = UserHolder.getUser().getId();
        return Result.ok(id);
    }

    @GetMapping("/info/{id}")
    public Result info(@PathVariable("id") Long userId){
        // 查询详情
        UserInfo info = userInfoService.getById(userId);
        if (info == null) {
            // 没有详情，应该是第一次查看详情
            return Result.ok();
        }
        info.setCreateTime(null);
        info.setUpdateTime(null);
        // 返回
        return Result.ok(info);
    }

    @GetMapping("/sign/count")
    public Result userSignCount(){
        return Result.ok(userService.getMonthSignCount());
    }
}
