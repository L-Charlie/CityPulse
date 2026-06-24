package com.cityPulse.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.cityPulse.dto.LoginFormDTO;
import com.cityPulse.dto.Result;
import com.cityPulse.dto.UserDTO;
import com.cityPulse.entity.User;
import com.cityPulse.mapper.UserMapper;
import com.cityPulse.service.IUserService;
import com.cityPulse.utils.PasswordEncoder;
import com.cityPulse.utils.RedisUtils;
import com.cityPulse.utils.UserHolder;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static com.cityPulse.utils.RedisConstants.*;

/**
 * <p>
 * 服务实现类
 * </p>
 *
 * @author opauls
 * @since 2021-12-22
 */
@Service
public class UserServiceImpl extends ServiceImpl<UserMapper, User> implements IUserService {

    @Resource
    RedisUtils redisUtils;

    @Override
    public List<UserDTO> getListByIds(Set<String> strings) {
        List<UserDTO> userDTOList = new ArrayList<>();
        List<Long> commonKey = strings.stream().map(Long::valueOf).collect(Collectors.toList());
        List<User> ListById = listByIds(commonKey);
        for(User userById : ListById){
            if(userById==null) continue;
            UserDTO userDTO = new UserDTO();
            userDTO.setIcon(userById.getIcon());
            userDTO.setId(userById.getId());
            userDTO.setNickName(userById.getNickName());
            userDTOList.add(userDTO);
        }
        return userDTOList;
    }

    @Override
    public Long getMonthSignCount() {
        String signKey=USER_SIGN_KEY+UserHolder.getUser().getId()+":"+ LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMM"));
        Long monthSignCount = redisUtils.getMonthSignCount(signKey);

        int count=0;
        int daysOfMonth=LocalDate.now().getDayOfMonth();
        for(int i=daysOfMonth-1;i>=0;i--){
            if(((monthSignCount.intValue()>>i)&1)==1) count++;
            else break;
        }
        return Long.valueOf(count);
    }

    @Override
    public void sign() {
        String signKey=USER_SIGN_KEY+UserHolder.getUser().getId()+":"+LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMM"));
        redisUtils.signRedis(signKey);
    }

    @Override
    public UserDTO getUserDtoById(Long id) {
        UserDTO userDTO = new UserDTO();
        User byId = getById(id);
        userDTO.setNickName(byId.getNickName());
        userDTO.setIcon(byId.getIcon());
        userDTO.setId(id);
        return userDTO;
    }

    @Override
    public void setPhoneCode(String phone, String code) {
        String codeKey = LOGIN_CODE_KEY + phone;
        redisUtils.set(codeKey,code,LOGIN_CODE_TTL);
    }

    @Override
    public Result isLogin(LoginFormDTO loginForm) {
        String phone = loginForm.getPhone();
        String code  = loginForm.getCode();
        String pwd   = loginForm.getPassword();

        // 1. 两种凭据都没给 → 非法请求
        if (code == null && pwd == null) {
            return Result.fail("参数非法：缺少验证码或密码");
        }

        // 2. 根据手机号查用户
        QueryWrapper<User> wrapper = new QueryWrapper<>();
        wrapper.eq("phone", phone);
        User user = getOne(wrapper);
        if (user == null) {
            return Result.fail("手机号未注册");
        }

        // 3. 分路径校验
        if (code != null) {
            // === 验证码登录 ===
            String cachedCode = redisUtils.getRaw(LOGIN_CODE_KEY + phone);
            if (cachedCode == null || !cachedCode.equals(code)) {
                return Result.fail("验证码错误");
            }
        } else {
            // === 密码登录 ===
            if (!PasswordEncoder.matches(user.getPassword(), pwd)) {
                return Result.fail("密码错误");
            }
        }

        // 4. 校验通过，返回 User
        return Result.ok(user);
    }

    @Override
    public void setToken(User user, String token) {
        // 组装 UserDTO 存入 Redis（key=token，value=用户信息）
        UserDTO userDTO = new UserDTO();
        userDTO.setId(user.getId());
        userDTO.setNickName(user.getNickName());
        userDTO.setIcon(user.getIcon());
        redisUtils.set(LOGIN_USER_KEY + token, userDTO, LOGIN_USER_TTL);

        // 4. 存入 ThreadLocal（兼容已有代码）
        UserHolder.saveUser(userDTO);
    }
}
