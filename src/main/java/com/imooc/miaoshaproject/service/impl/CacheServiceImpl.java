package com.imooc.miaoshaproject.service.impl;

import com.github.benmanes.caffeine.cache.Caffeine;
//import com.google.common.cache.Cache;
import com.github.benmanes.caffeine.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.imooc.miaoshaproject.service.CacheService;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Created by hzllb on 2019/2/16.
 */
@Service
public class CacheServiceImpl implements CacheService {

    private Cache<String,Object> commonCache = null;
    private Cache<String,Integer> salesCache = null;

    // 执行完在构建bean
    @PostConstruct
    public void init(){
        commonCache = Caffeine.newBuilder()
                //设置缓存容器的初始容量为10
                .initialCapacity(10)
                //设置缓存中最大可以存储100个KEY,超过100个之后会按照LRU的策略移除缓存项
                .maximumSize(100)
                //设置写缓存后多少秒过期
                .expireAfterWrite(300, TimeUnit.SECONDS)
                .<String, Object>build();;
        // 销量独立于商品资料，最多保持 2 秒旧值；到期后按 Key 合并一次数据库读取。
        salesCache = Caffeine.newBuilder().maximumSize(100)
                .expireAfterWrite(2, TimeUnit.SECONDS).<String, Integer>build();
    }

    @Override
    public void setCommonCache(String key, Object value) {
            commonCache.put(key,value);
    }

    @Override
    public Object getFromCommonCache(String key) {
        return commonCache.getIfPresent(key);
    }

    @Override
    public Object getOrLoad(String key, Function<String, Object> loader) {
        return commonCache.get(key, loader);
    }

    @Override
    public Integer getOrLoadSales(String key, Function<String, Integer> loader) {
        return salesCache.get(key, loader);
    }
}
