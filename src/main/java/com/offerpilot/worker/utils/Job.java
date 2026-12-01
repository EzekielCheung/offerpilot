package com.offerpilot.worker.utils;

import lombok.Data;

import java.io.Serializable;

/**
 * @author OfferPilot
 * OfferPilot 职航 - 求职自动化控制台
 */
@Data
public class Job implements Serializable {
    /**
     * 岗位链接
     */
    private String href;

    /**
     * 岗位名称
     */
    private String jobName;

    /**
     * 岗位地区
     */
    private String jobArea;

    /**
     * 岗位信息
     */
    private String jobInfo;

    /**
     * 岗位薪水
     */
    private String salary;

    /**
     * 公司标签
     */
    private String companyTag;

    /**
     * HR名称
     */
    private String recruiter;

    /**
     * 公司名字
     */
    private String companyName;

    /**
     * 公司信息
     */
    private String companyInfo;

    /**
     * Boss 岗位加密 ID（来自详情接口的 jobInfo.encryptId）。
     *
     * <p>用来在投递前判断"这个岗位是不是已经沟通过"——命中就不必再新开标签页
     * 打开详情了，直接跳过。其它平台不用这个字段，留空即可。
     */
    private String encryptId;

    @Override
    public String toString() {
        return String.format("【%s, %s, %s, %s, %s, %s】", companyName, jobName, jobArea, salary, companyTag, recruiter);
    }
}


