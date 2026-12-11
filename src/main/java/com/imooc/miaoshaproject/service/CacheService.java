package com.imooc.miaoshaproject.service;

import java.util.function.Function;

/**
 * Created by hzllb on 2019/2/16.
 */
//封装本地缓存操作类
public interface CacheService {
    //存方法
    void setCommonCache(String key,Object value);

    //取方法
    Object getFromCommonCache(String key);

    /** 同一实例中，同一 Key 的并发未命中只由一个线程执行加载函数。 */
    Object getOrLoad(String key, Function<String, Object> loader);

    /** 销量使用独立短 TTL，避免跟随商品资料快照长期陈旧。 */
    Integer getOrLoadSales(String key, Function<String, Integer> loader);
}
