"""按所选商品和活动从 MySQL、Redis 读取事实，并比较基线以来的增量。

判定口径沿用 README「压测与一致性检查」：在单活动、无其他流量、消息已收敛的一轮内，
Redis 库存减少量 = MySQL 库存减少量 = 本轮成功订单购买数量 = 销量增量。
历史种子数据含旧订单和没有消费记录的旧流水，因此只比较基线以来的增量。
"""
import datasource

# 一次查询取齐库存事实，同时核对活动仍然属于所选商品。
SNAPSHOT_SQL = """
SELECT 'promo', item_id FROM promo WHERE id = {promo} AND item_id = {item}
UNION ALL SELECT 'stock', stock FROM item_stock WHERE item_id = {item}
UNION ALL SELECT 'sales', sales FROM item WHERE id = {item}
UNION ALL SELECT 'ordered', COALESCE(SUM(amount), 0) FROM order_info WHERE item_id = {item} AND promo_id = {promo}
UNION ALL SELECT 'committed', COALESCE(SUM(amount), 0) FROM stock_log WHERE item_id = {item} AND status = 2
UNION ALL SELECT 'consumed', COALESCE(SUM(amount), 0) FROM stock_consume_log WHERE item_id = {item};
"""


def snapshot(secrets, target):
    """用已校验的整数 (商品 ID, 活动 ID) 读取库存事实；关联无效时不返回快照。"""
    item_id, promo_id = target
    sql = SNAPSHOT_SQL.format(item=item_id, promo=promo_id)
    values = {cells[0]: int(cells[1])
              for cells in (line.split('\t') for line in datasource.mysql(sql, secrets))}
    if 'promo' not in values:
        raise datasource.SourceError(f'活动 {promo_id} 未绑定商品 {item_id}，请重新选择。')
    missing = {'stock', 'sales', 'ordered', 'committed', 'consumed'} - set(values)
    if missing:
        raise datasource.SourceError('库存事实查询缺少数据项：%s' % '、'.join(sorted(missing)))
    return {
        'dbStock': values['stock'],
        'sales': values['sales'],
        'ordered': values['ordered'],
        'committed': values['committed'],
        'consumed': values['consumed'],
        'redisStock': datasource.int_or_none(
            datasource.redis('GET', f'promo_item_stock_{item_id}', secrets=secrets)),
    }


def deltas(baseline, current):
    """计算基线到当前的各项增量；库存类取减少量，其余取增加量，方向统一为「本轮卖出件数」。"""
    if baseline is None or current is None:
        return None
    result = {
        'redis': None,
        'db': baseline['dbStock'] - current['dbStock'],
        'ordered': current['ordered'] - baseline['ordered'],
        'sales': current['sales'] - baseline['sales'],
        'committed': current['committed'] - baseline['committed'],
        'consumed': current['consumed'] - baseline['consumed'],
    }
    if baseline['redisStock'] is not None and current['redisStock'] is not None:
        result['redis'] = baseline['redisStock'] - current['redisStock']
    return result


def verdict(baseline, current):
    """返回 (结论, 增量表或说明)，结论用于页面上的印章。

    missing-baseline  还没有记录基线
    unprepared        Redis 库存尚未预热
    inconsistent      各项增量对不上，属于需要排查的异常
    in-flight         只有 MQ 消费尚未跟上
    consistent        四项增量相等
    """
    if current is not None and current['redisStock'] is None:
        return 'unprepared', 'Redis 库存尚未预热'
    change = deltas(baseline, current)
    if change is None:
        return 'missing-baseline', '还没有记录基线'
    if change['redis'] is None:
        return 'unprepared', 'Redis 库存尚未预热'
    pending = change['committed'] - change['consumed']
    # 仅当差额确实能由未消费的流水解释时，才显示等待 MQ。
    if (pending > 0 and change['redis'] == change['ordered'] == change['sales'] == change['committed']
            and change['ordered'] - change['db'] == pending):
        return 'in-flight', change
    if pending != 0 or len({change['redis'], change['db'], change['ordered'], change['sales']}) != 1:
        return 'inconsistent', change
    return 'consistent', change


def redis_keys(user_id, secrets, target):
    """读取所选活动、商品和已登录用户的 Redis Key、值和剩余有效期。"""
    item_id, promo_id = target
    keys = [
        (f'promo_item_stock_{item_id}', '活动库存'),
        (f'promo_item_stock_invalid_{item_id}', '售罄标记'),
        (f'promo_door_count_{promo_id}', '大闸计数'),
        (f'item_{item_id}', '商品详情缓存'),
        (f'item_validate_{item_id}', '下单校验缓存'),
    ]
    if user_id:
        keys += [
            (f'promo_token_{promo_id}_userid_{user_id}_itemid_{item_id}', '秒杀令牌'),
            (f'verify_code_{user_id}', '图形验证码'),
            (f'user_calidate_{user_id}', '用户校验缓存'),
        ]
    result = []
    for key, label in keys:
        value = datasource.redis('GET', key, secrets=secrets)
        ttl = datasource.redis('TTL', key, secrets=secrets)
        result.append({
            'key': key,
            'label': label,
            'value': value[:160] if value else None,
            'ttl': int(ttl) if ttl.lstrip('-').isdigit() else None,
        })
    return result


def stock_logs(secrets, item_id):
    """按商品查询一小段库存流水。

    stock_log 没有时间字段，UUID 也不含时间信息，因此只能按主键顺序取一小段，
    不能据此判断哪条是「最新」；要看单笔结果请用下单后记下的 stockLogId。
    """
    lines = datasource.mysql(
        f'SELECT stock_log_id, amount, status FROM stock_log WHERE item_id = {item_id} ORDER BY stock_log_id LIMIT 10;',
        secrets)
    return [{'id': cells[0], 'amount': int(cells[1]), 'status': int(cells[2])}
            for cells in (line.split('\t') for line in lines)]


def status_counts(secrets, item_id):
    """按状态统计所选商品的流水；status=1 长期不变属于需要核查的悬挂流水。"""
    lines = datasource.mysql(
        f'SELECT status, COUNT(*) FROM stock_log WHERE item_id = {item_id} GROUP BY status;', secrets)
    return {int(cells[0]): int(cells[1]) for cells in (line.split('\t') for line in lines)}
