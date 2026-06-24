package com.hmdp.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.hmdp.dto.LoginFormDTO;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.User;

import java.util.List;
import java.util.Set;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IUserService extends IService<User> {
    List<UserDTO> getListByIds(Set<String> strings);

    Long getMonthSignCount();

    void sign();

    UserDTO getUserDtoById(Long id);

    void setPhoneCode(String phone, String code);

    Result isLogin(LoginFormDTO loginForm);
}
