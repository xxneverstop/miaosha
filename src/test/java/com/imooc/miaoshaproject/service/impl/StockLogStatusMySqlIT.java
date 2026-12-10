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
        assertEquals(Integer.valueOf(30005), failCodeOf(stockLogId));
    }

    /**
     * status=2 不能被失败回调覆盖，已是 status=3 的流水也不会重复改写。
     */
    @Test
    public void conditionalUpdateProtectsCommittedStateAndIsIdempotent() {
        String committedLogId = createStockLog(2);
        String rolledBackLogId = createStockLog(3);
        StockLogService service = transactionalService();

        assertEquals(false, service.markRollbackIfPending(committedLogId, 30005));
        assertEquals(Integer.valueOf(2), statusOf(committedLogId));
        assertEquals(false, service.markRollbackIfPending(rolledBackLogId, 30005));
        assertEquals(Integer.valueOf(3), statusOf(rolledBackLogId));

        String pendingLogId = createStockLog(1);
        assertEquals(true, service.markRollbackIfPending(pendingLogId, 30005));
        assertEquals(false, service.markRollbackIfPending(pendingLogId, 30001));
        assertEquals(Integer.valueOf(3), statusOf(pendingLogId));
        assertEquals(Integer.valueOf(30005), service.getById(pendingLogId).getFailCode());
    }

    /**
     * 双线程并发使用相同 (user_id, request_id) 登记流水时，唯一索引保证只写入一行，
     * 另一线程捕获冲突后安全回查到同一条流水记录。
     */
    @Test
    public void concurrentCreateOrFindResolvesUniqueKeyConflict() throws Exception {
        StockLogService service = transactionalService();
        final int userId = 9001;
        final String requestId = "it-req-" + UUID.randomUUID().toString().replace("-", "");
        final java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(2);
        final java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<StockLogService.CreateResult> task = () -> {
                ready.countDown();
                start.await();
                return service.createOrFind(userId, requestId, 1, 6, 1);
            };
            java.util.concurrent.Future<StockLogService.CreateResult> first = pool.submit(task);
            java.util.concurrent.Future<StockLogService.CreateResult> second = pool.submit(task);
            ready.await();
            start.countDown();

            StockLogService.CreateResult r1 = first.get();
            StockLogService.CreateResult r2 = second.get();
            stockLogIds.add(r1.getStockLog().getStockLogId());
            if (!r2.getStockLog().getStockLogId().equals(r1.getStockLog().getStockLogId())) {
                stockLogIds.add(r2.getStockLog().getStockLogId());
            }

            // 只有一个线程真正创建了流水，两个线程最终看到的 stockLogId 必须完全一致。
            assertEquals(true, r1.isCreated() ^ r2.isCreated());
            assertEquals(r1.getStockLog().getStockLogId(), r2.getStockLog().getStockLogId());
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM stock_log WHERE user_id = ? AND request_id = ?",
                    Integer.class, userId, requestId);
            assertEquals(Integer.valueOf(1), count);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * status=1 条件更新为 status=2 时同步写入 order_id；已提交或已回滚记录不会被重复改写。
     */
    @Test
    public void markCommittedIfPendingWritesOrderIdAtomically() {
        StockLogService service = transactionalService();
        String requestId = "it-commit-" + UUID.randomUUID().toString().replace("-", "");
        StockLogService.CreateResult created = service.createOrFind(9002, requestId, 1, 6, 1);
        String stockLogId = created.getStockLog().getStockLogId();
        stockLogIds.add(stockLogId);

        assertEquals(true, service.markCommittedIfPending(stockLogId, "2026120800000100"));
        assertEquals(false, service.markCommittedIfPending(stockLogId, "2026120800000200"));
        StockLogDO committed = service.getByUserAndRequestId(9002, requestId);
        assertEquals(Integer.valueOf(2), committed.getStatus());
        assertEquals("2026120800000100", committed.getOrderId());
    }

    /**
     * 给库存流水服务装上真实事务拦截器，验证 REQUIRES_NEW 的运行效果。
     */
    private static StockLogService transactionalService() {
        StockLogServiceImpl target = new StockLogServiceImpl();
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
     * 从事务外读取失败码，证明它与 status=3 在独立事务中一起提交。
     */
    private Integer failCodeOf(String stockLogId) {
        return jdbc.queryForObject("SELECT fail_code FROM stock_log WHERE stock_log_id = ?", Integer.class, stockLogId);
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
            service.markRollbackIfPending(stockLogId, 30005);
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
