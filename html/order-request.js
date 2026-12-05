/* Shares account-scoped request storage and order/result handling between the two item pages. */
var OrderRequest = (function () {
    var busy = false;

    function uuid() {
        var bytes = window.crypto.getRandomValues(new Uint8Array(16));
        bytes[6] = (bytes[6] & 15) | 64;
        bytes[8] = (bytes[8] & 63) | 128;
        var hex = Array.prototype.map.call(bytes, function (value) {
            return ("0" + value.toString(16)).slice(-2);
        }).join("");
        return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join("-");
    }

    function show(message) {
        $("#order-result").text(message);
    }

    function api(method, path, values) {
        return $.ajax({type: method, url: "http://" + g_host + "/order/" + path,
            data: values, timeout: 10000, xhrFields: {withCredentials: true}});
    }

    function open(item, retry, verifyCode) {
        if (busy || !item.id) return;
        var token = localStorage.getItem("token");
        var account = localStorage.getItem("orderUserId");
        if (!token || !/^[1-9][0-9]*$/.test(account)) {
            if (retry) window.location.href = "login.html";
            return;
        }
        var key = "order-request:" + g_host + ":" + account + ":" + item.id;
        var request;
        var saved;
        try {
            saved = JSON.parse(localStorage.getItem(key));
            if (!saved && !retry) return;
            request = saved || {requestId: uuid(), itemId: item.id, amount: 1, promoId: item.promoId || null};
            if (!saved) localStorage.setItem(key, JSON.stringify(request));
        } catch (error) {
            show("无法保存下单请求号，请检查浏览器存储。");
            return;
        }
        busy = true;
        function waiting() {
            show("下单结果待确认。刷新页面可继续查询。请求号 " + request.requestId);
            busy = false;
        }
        function completed(response) {
            var data = response.data || {};
            if (response.status === "pending") {
                waiting();
                return;
            }
            if (data.stockLogId && localStorage.getItem(key) === JSON.stringify(request)) {
                localStorage.removeItem(key);
            }
            show(response.status === "success" ? "下单成功，订单号 " + data.orderId : data.errMsg || "下单失败");
            busy = false;
            if (data.errCode === 20003) window.location.href = "login.html";
        }
        function submit() {
            var body = $.extend({token: token}, request);
            if (!request.promoId || verifyCode === undefined) {
                api("POST", "createorder", body).done(completed).fail(waiting);
                return;
            }
            api("POST", "generatetoken", {token: token, itemId: request.itemId, promoId: request.promoId,
                verifyCode: verifyCode}).done(function (response) {
                if (response.status !== "success") {
                    completed(response);
                    return;
                }
                body.promoToken = response.data;
                api("POST", "createorder", body).done(completed).fail(waiting);
            }).fail(waiting);
        }

        if (saved) {
            // Resolve the previous attempt before using another promo token or sending any order.
            api("GET", "result", {token: token, requestId: request.requestId}).done(function (response) {
                if (response.status === "pending" && response.data.found === false) {
                    if (retry) {
                        submit();
                    } else {
                        show("暂未查到下单记录。再次点击下单会用原参数重试。请求号 " + request.requestId);
                        busy = false;
                    }
                } else {
                    completed(response);
                }
            }).fail(waiting);
        } else {
            submit();
        }
    }

    return {
        check: function (itemId) { open({id: itemId}, false); },
        place: function (item, verifyCode) { open(item, true, verifyCode); }
    };
}());
