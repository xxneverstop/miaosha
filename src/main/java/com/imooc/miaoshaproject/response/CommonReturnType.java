package com.imooc.miaoshaproject.response;

/**
 * 统一封装 HTTP 接口的处理状态和业务数据。
 *
 * status=success 表示成功，status=fail 表示明确失败，status=pending 表示事务结果待确认。
 */
public class CommonReturnType {
    // 表明请求处理结果，可取 success、fail 或 pending。pending 表示事务结果暂时待确认。
    private String status;

    // status=success 时 data 返回业务数据，status=fail 时 data 返回错误信息，
    // status=pending 时 data 返回待确认事务的关联信息。
    private Object data;

    /**
     * 创建 success 响应。
     *
     * @param result 成功响应数据
     * @return success 状态响应
     */
    public static CommonReturnType create(Object result){
        return CommonReturnType.create(result,"success");
    }

    /**
     * 创建指定状态的响应，pending 用于保留待确认事务的关联数据。
     *
     * @param result 响应数据
     * @param status success、fail 或 pending
     * @return 通用响应对象
     */
    public static CommonReturnType create(Object result,String status){
        CommonReturnType type = new CommonReturnType();
        type.setStatus(status);
        type.setData(result);
        return type;
    }

    /**
     * @return 当前响应状态
     */
    public String getStatus() {
        return status;
    }

    /**
     * @param status 响应状态
     */
    public void setStatus(String status) {
        this.status = status;
    }

    /**
     * @return 响应业务数据或错误数据
     */
    public Object getData() {
        return data;
    }

    /**
     * @param data 响应业务数据或错误数据
     */
    public void setData(Object data) {
        this.data = data;
    }
}
