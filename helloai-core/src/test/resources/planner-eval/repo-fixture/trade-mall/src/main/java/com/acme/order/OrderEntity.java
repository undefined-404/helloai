package com.acme.order;

import com.baomidou.mybatisplus.annotation.TableName;

@TableName("order_info")
public class OrderEntity {
    private Long id;
    private String orderNo;
    private String status;
}
