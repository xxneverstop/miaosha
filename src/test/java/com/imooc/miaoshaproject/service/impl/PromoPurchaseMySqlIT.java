package com.imooc.miaoshaproject.service.impl;

import com.imooc.miaoshaproject.dao.PromoPurchaseMapper;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 在专用本机 MySQL 测试库验证活动资格唯一键和事务回滚。
 * 需要先由用户执行活动资格迁移；测试只清理自己创建的资格行。
 */
public class PromoPurchaseMySqlIT {
    private static JdbcTemplate jdbc;
    private static PromoPurchaseMapper mapper;
    private static TransactionTemplate transaction;
    private static final int PROMO_ID = 1900000000;
    private final int userId = 1000000000 + new Random().nextInt(800000000);

    @BeforeClass
    public static void connectToTestDatabase() throws Exception {
        String url = required("MIAOSHA_STOCK_IT_JDBC_URL");
        String database = requireLocalTestDatabase(url);
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url,
                required("MIAOSHA_STOCK_IT_USERNAME"), required("MIAOSHA_STOCK_IT_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        assertEquals(database, jdbc.queryForObject("SELECT DATABASE()", String.class));
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setMapperLocations(new Resource[]{new ClassPathResource("mapping/PromoPurchaseMapper.xml")});
        mapper = new SqlSessionTemplate(factory.getObject()).getMapper(PromoPurchaseMapper.class);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @After
    public void deleteFixture() {
        jdbc.update("DELETE FROM promo_purchase WHERE promo_id = ? AND user_id = ?", PROMO_ID, userId);
    }

    /** 两个不同请求同时认领同一活动资格时，数据库只提交一行。 */
    @Test
    public void concurrentClaimsHaveOneWinner() throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Boolean> claim = () -> {
                ready.countDown();
                start.await();
                try {
                    return transaction.execute(status -> mapper.insert(PROMO_ID, userId) == 1);
                } catch (DuplicateKeyException duplicate) {
                    return false;
                }
            };
            Future<Boolean> first = pool.submit(claim);
            Future<Boolean> second = pool.submit(claim);
            ready.await();
            start.countDown();
            assertTrue(first.get() ^ second.get());
            assertEquals(Integer.valueOf(1), count());
        } finally {
            pool.shutdownNow();
        }
    }

    /** 认领后订单事务失败时，资格同步回滚，新请求可以重新认领。 */
    @Test
    public void rolledBackClaimCanBeRetried() {
        try {
            transaction.execute(status -> {
                mapper.insert(PROMO_ID, userId);
                throw new IllegalStateException("injected order rollback");
            });
            fail("Expected injected rollback");
        } catch (IllegalStateException expected) {
            assertEquals(Integer.valueOf(0), count());
        }
        assertEquals(Boolean.TRUE, transaction.execute(status -> mapper.insert(PROMO_ID, userId) == 1));
        assertEquals(Integer.valueOf(1), count());
    }

    private Integer count() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM promo_purchase WHERE promo_id = ? AND user_id = ?",
                Integer.class, PROMO_ID, userId);
    }

    /** 测试只能访问本机具名专用库，防止误写应用默认库。 */
    private static String requireLocalTestDatabase(String url) {
        if (!url.startsWith("jdbc:mysql://")) {
            throw new IllegalArgumentException("Expected local MySQL test database");
        }
        URI uri = URI.create(url.substring("jdbc:".length()));
        String path = uri.getPath();
        if (!("127.0.0.1".equals(uri.getHost()) || "localhost".equalsIgnoreCase(uri.getHost())
                || "[::1]".equals(uri.getHost())) || uri.getUserInfo() != null || path == null
                || !path.matches("/miaosha_stock_consume_it(?:_[a-z0-9]+)*")) {
            throw new IllegalArgumentException("Use a loopback miaosha_stock_consume_it database");
        }
        return path.substring(1);
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalStateException("Set " + name + " before running PromoPurchaseMySqlIT");
        }
        return value;
    }
}
