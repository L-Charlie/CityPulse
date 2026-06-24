package com.cityPulse.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.cityPulse.dto.LoginFormDTO;
import com.cityPulse.dto.Result;
import com.cityPulse.dto.UserDTO;
import com.cityPulse.entity.User;

import java.util.List;
import java.util.Set;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author opaul
 * @since 2021-12-22
 */
public interface IUserService extends IService<User> {
    List<UserDTO> getListByIds(Set<String> strings);

    Long getMonthSignCount();

    void sign();

    Result isLogin(LoginFormDTO loginForm);

    void setToken(User user, String token);
}
