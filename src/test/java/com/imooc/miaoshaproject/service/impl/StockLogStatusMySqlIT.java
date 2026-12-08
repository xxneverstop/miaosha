package com.imooc.miaoshaproject.service.impl;

import com.imooc.miaoshaproject.dao.StockLogDOMapper;
import com.imooc.miaoshaproject.dao.StockLogStatusMapper;
import com.imooc.miaoshaproject.dataobject.StockLogDO;
import com.imooc.miaoshaproject.service.StockLogService;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.lang.reflect.Field;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/**
 * 使用专用本机 MySQL 验证库存流水状态的独立事务和条件更新。
 *
 * 测试通过真实 Mapper、真实数据库事务和 Spring 事务代理验证 status=1 到 status=3 的提交、
 * status=2 的保护以及重复回调的幂等行为。测试库配置使用 MIAOSHA_STOCK_IT_* 环境变量。
 */
public class StockLogStatusMySqlIT {

    private static JdbcTemplate jdbc;
    private static DataSourceTransactionManager transactionManager;
    private static StockLogDOMapper stockLogMapper;
    private static StockLogStatusMapper stockLogStatusMapper;

    private final List<String> stockLogIds = new ArrayList<>();

    /**
     * 连接专用测试库，并加载生成 Mapper 与自定义状态 Mapper。
     */
    @BeforeClass
    public static void connectToTestDatabase() throws Exception {
        String jdbcUrl = requiredEnvironmentVariable("MIAOSHA_STOCK_IT_JDBC_URL");
        String database = requireLocalTestDatabase(jdbcUrl);
        DriverManagerDataSource dataSource = new DriverManagerDataSource(jdbcUrl,
                requiredEnvironmentVariable("MIAOSHA_STOCK_IT_USERNAME"),
                requiredEnvironmentVariable("MIAOSHA_STOCK_IT_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        assertEquals("Integration test must use its dedicated database", database,
                jdbc.queryForObject("SELECT DATABASE()", String.class));

        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setMapperLocations(new Resource[]{
                new ClassPathResource("mapping/StockLogDOMapper.xml"),
                new ClassPathResource("mapping/StockLogStatusMapper.xml")});
        SqlSessionTemplate session = new SqlSessionTemplate(factory.getObject());
        stockLogMapper = session.getMapper(StockLogDOMapper.class);
        stockLogStatusMapper = session.getMapper(StockLogStatusMapper.class);
        transactionManager = new DataSourceTransactionManager(dataSource);
    }

    /**
     * 每个用例结束后只清理本轮创建的流水，避免影响专用测试库中的其他数据。
     */
    @After
    public void deleteFixtures() {
        for (String stockLogId : stockLogIds) {
            jdbc.update("DELETE FROM stock_log WHERE stock_log_id = ?", stockLogId);
        }
    }

    /**
     * 内层 REQUIRES_NEW 在外层事务回滚后仍保留 status=3。
     */
    @Test
    public void requiresNewRollbackMarkerCommitsWhenOuterTransactionRollsBack() {
        String stockLogId = createStockLog(1);
        StockLogService service = transactionalService();
        RollbackCaller caller = transactionalRollbackCaller(service);

        try {
            caller.markAndRollback(stockLogId);
            fail("Expected the outer transaction to fail");
        } catch (IllegalStateException expected) {
            // 外层事务故意回滚，内层独立事务应已提交流水状态。
        }

        assertEquals(Integer.valueOf(3), statusOf(stockLogId));
    }

    /**
     * status=2 不能被失败回调覆盖，已是 status=3 的流水也不会重复改写。
     */
    @Test
    public void conditionalUpdateProtectsCommittedStateAndIsIdempotent() {
        String committedLogId = createStockLog(2);
        String rolledBackLogId = createStockLog(3);
        StockLogService service = transactionalService();

        assertEquals(false, service.markRollbackIfPending(committedLogId));
        assertEquals(Integer.valueOf(2), statusOf(committedLogId));
        assertEquals(false, service.markRollbackIfPending(rolledBackLogId));
        assertEquals(Integer.valueOf(3), statusOf(rolledBackLogId));

        String pendingLogId = createStockLog(1);
        assertEquals(true, service.markRollbackIfPending(pendingLogId));
        assertEquals(false, service.markRollbackIfPending(pendingLogId));
        assertEquals(Integer.valueOf(3), statusOf(pendingLogId));
    }

    /**
     * 给库存流水服务装上真实事务拦截器，验证 REQUIRES_NEW 的运行效果。
     */
    private static StockLogService transactionalService() {
        StockLogServiceImpl target = new StockLogServiceImpl();
        setField(target, "stockLogDOMapper", stockLogMapper);
        setField(target, "stockLogStatusMapper", stockLogStatusMapper);
        ProxyFactory factory = new ProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAdvice(new TransactionInterceptor(transactionManager, new AnnotationTransactionAttributeSource()));
        return (StockLogService) factory.getProxy();
    }

    /**
     * 给外层故障调用装上 REQUIRED 事务，制造外层回滚窗口。
     */
    private static RollbackCaller transactionalRollbackCaller(StockLogService service) {
        RollbackCaller target = new RollbackCaller(service);
        ProxyFactory factory = new ProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAdvice(new TransactionInterceptor(transactionManager, new AnnotationTransactionAttributeSource()));
        return (RollbackCaller) factory.getProxy();
    }

    /**
     * 在专用测试库创建一条指定状态的库存流水。
     *
     * @param status 初始流水状态
     * @return 新建流水编号
     */
    private String createStockLog(int status) {
        String stockLogId = UUID.randomUUID().toString().replace("-", "");
        StockLogDO stockLog = new StockLogDO();
        stockLog.setStockLogId(stockLogId);
        stockLog.setItemId(7);
        stockLog.setAmount(1);
        stockLog.setStatus(status);
        stockLogMapper.insertSelective(stockLog);
        stockLogIds.add(stockLogId);
        return stockLogId;
    }

    /**
     * 从事务外读取流水状态，确认独立事务是否已经提交。
     */
    private Integer statusOf(String stockLogId) {
        return jdbc.queryForObject("SELECT status FROM stock_log WHERE stock_log_id = ?", Integer.class, stockLogId);
    }

    /**
     * 为事务集成测试注入真实 Mapper。
     */
    private static void setField(Object target, String name, Object value) {
        try {
            Field field = StockLogServiceImpl.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Failed to inject test dependency " + name, e);
        }
    }

    /**
     * 通过外层事务故意回滚，验证流水标记方法确实使用了独立事务。
     */
    private static class RollbackCaller {
        private final StockLogService service;

        private RollbackCaller(StockLogService service) {
            this.service = service;
        }

        @Transactional(rollbackFor = Exception.class)
        public void markAndRollback(String stockLogId) {
            service.markRollbackIfPending(stockLogId);
            throw new IllegalStateException("injected outer rollback");
        }
    }

    /**
     * 只允许连接本机、专用名称的 MySQL 测试库。
     */
    private static String requireLocalTestDatabase(String jdbcUrl) {
        if (!jdbcUrl.startsWith("jdbc:mysql://")) {
            throw new IllegalArgumentException("Expected a JDBC URL for the local stock-log test database");
        }
        URI uri = URI.create(jdbcUrl.substring("jdbc:".length()));
        String host = uri.getHost();
        String path = uri.getPath();
        if (!("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host) || "[::1]".equals(host))
                || uri.getUserInfo() != null || path == null || !path.matches("/miaosha_stock_consume_it(?:_[a-z0-9]+)*")) {
            throw new IllegalArgumentException("Use a loopback MySQL host and a miaosha_stock_consume_it database");
        }
        return path.substring(1);
    }

    /**
     * 缺少专用测试库配置时立即失败，避免把测试写入应用默认数据库。
     */
    private static String requiredEnvironmentVariable(String name) {
        String value = System.getenv(name);
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalStateException("Set " + name + " before running StockLogStatusMySqlIT");
        }
        return value;
    }
}
