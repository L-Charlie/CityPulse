package com.hmdp.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.User;
import com.hmdp.mapper.UserMapper;
import com.hmdp.service.IUserService;
import com.hmdp.utils.RedisUtils;
import com.hmdp.utils.UserHolder;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static com.hmdp.utils.RedisConstants.USER_SIGN_KEY;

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
}
