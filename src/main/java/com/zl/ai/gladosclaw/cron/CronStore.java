package com.zl.ai.gladosclaw.cron;

import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.List;

@Getter
@Setter
/**
 * 定时任务存储类
 * 负责持久化存储所有定时任务的配置和状态
 */
public class CronStore {

    private int version = 1;
    private List<CronJob> jobs = new ArrayList<>();

    public CronStore() {}


}
