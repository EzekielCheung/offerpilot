package com.offerpilot.application.service;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.offerpilot.application.entity.BlacklistEntity;
import com.offerpilot.application.mapper.BlacklistMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Collection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 黑名单查询范围：必须是「全局池 + 本平台」。
 *
 * <p>这段语义曾把三个平台的黑名单同时搞空过：库里 12-09 之前的 141 条全部按平台分开存
 * （boss/liepin/zhilian），{@code all} 一行都没有，而读侧只查 {@code 'all'}，
 * 也没有任何迁移代码。一换版本，黑名单就整体失效，已拉黑的公司被重新投递。</p>
 *
 * <p>这里不去连数据库，而是把 mapper 收到的 wrapper 抓下来，直接看它拼出的
 * WHERE 条件里带了哪几个 platform 值——这才是"会不会漏读存量数据"的真正判据。</p>
 */
class BlacklistScopeTest {

    /**
     * LambdaQueryWrapper 只有在表元数据就绪后才会把条件渲染成 SQL；
     * 纯单测没有 Spring 容器，这里手动初始化一次，否则 getTargetSql() 会报
     * "can not find lambda cache for this entity"。
     */
    @org.junit.jupiter.api.BeforeAll
    static void initTableInfo() {
        com.baomidou.mybatisplus.core.MybatisConfiguration configuration =
                new com.baomidou.mybatisplus.core.MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        org.apache.ibatis.builder.MapperBuilderAssistant assistant =
                new org.apache.ibatis.builder.MapperBuilderAssistant(configuration, "");
        assistant.setCurrentNamespace("blacklist-scope-test");
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                assistant, BlacklistEntity.class);
    }

    /** 取出 wrapper 里所有条件实参值（含 platform 与 type 等） */
    private Collection<Object> platformValues(Wrapper<BlacklistEntity> wrapper) {
        // getParamNameValuePairs() 定义在 AbstractWrapper 上，Wrapper 接口没暴露
        com.baomidou.mybatisplus.core.conditions.AbstractWrapper<BlacklistEntity, ?, ?> aw =
                (com.baomidou.mybatisplus.core.conditions.AbstractWrapper<BlacklistEntity, ?, ?>) wrapper;
        // 条件里的 ? 占位与实参是渲染时才落进 paramNameValuePairs 的，先强制渲染一次
        aw.getTargetSql();
        return aw.getParamNameValuePairs().values();
    }

    @Test
    @DisplayName("scopeOf：本平台查询 = 全局池 + 本平台")
    void scopeOfCoversGlobalAndPlatform() {
        assertEquals(List.of("all", "boss"), BlacklistService.scopeOf("boss"));
        assertEquals(List.of("all", "liepin"), BlacklistService.scopeOf("liepin"));
        assertEquals(List.of("all", "zhilian"), BlacklistService.scopeOf("zhilian"));
    }

    @Test
    @DisplayName("scopeOf：空值或 all 只查全局池，不重复带出")
    void scopeOfFallsBackToGlobalOnly() {
        assertEquals(List.of("all"), BlacklistService.scopeOf(null));
        assertEquals(List.of("all"), BlacklistService.scopeOf(""));
        assertEquals(List.of("all"), BlacklistService.scopeOf("  "));
        assertEquals(List.of("all"), BlacklistService.scopeOf("all"));
    }

    @Test
    @DisplayName("list：WHERE 条件必须同时包含 all 与本平台，否则存量数据读不到")
    void listQueriesGlobalAndPlatform() {
        BlacklistMapper mapper = mock(BlacklistMapper.class);
        when(mapper.selectList(any())).thenReturn(List.of());
        BlacklistService service = new BlacklistService(mapper);

        service.list("liepin", BlacklistService.TYPE_COMPANY);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<BlacklistEntity>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).selectList(captor.capture());
        Wrapper<BlacklistEntity> wrapper = captor.getValue();

        Collection<Object> params = platformValues(wrapper);
        assertTrue(params.contains("all"), "查询必须覆盖全局池，实际参数=" + params);
        assertTrue(params.contains("liepin"), "查询必须覆盖本平台存量数据");

        String sql = wrapper.getTargetSql();
        assertTrue(sql.contains("IN"), "应当是 platform IN (...) 而不是 platform = ?，实际：" + sql);
        assertFalse(params.contains("boss") || params.contains("zhilian"),
                "不能把其它平台的词串进来，否则智联的 java/全栈 会拦掉 Boss 的技术岗");
    }

    @Test
    @DisplayName("add：写入统一落到 all，但查重要覆盖本平台，避免新旧两条并存")
    void addWritesGlobalButDedupesAgainstPlatformScope() {
        BlacklistMapper mapper = mock(BlacklistMapper.class);
        when(mapper.selectCount(any())).thenReturn(0L);
        when(mapper.insert(any(BlacklistEntity.class))).thenReturn(1);
        BlacklistService service = new BlacklistService(mapper);

        assertTrue(service.add("zhilian", BlacklistService.TYPE_JOB, " 全栈 "));

        // 写入的是全局池
        ArgumentCaptor<BlacklistEntity> entityCaptor = ArgumentCaptor.forClass(BlacklistEntity.class);
        verify(mapper).insert(entityCaptor.capture());
        assertEquals("all", entityCaptor.getValue().getPlatform());
        assertEquals("全栈", entityCaptor.getValue().getValue(), "值要 trim");

        // 查重覆盖 all + zhilian
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<BlacklistEntity>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).selectCount(captor.capture());
        Collection<Object> params = platformValues(captor.getValue());
        assertTrue(params.contains("all") && params.contains("zhilian"));
    }

    @Test
    @DisplayName("add：本平台已有同值记录时不再插入，避免全局池与存量重复")
    void addSkipsWhenPlatformRecordExists() {
        BlacklistMapper mapper = mock(BlacklistMapper.class);
        when(mapper.selectCount(any())).thenReturn(1L);
        BlacklistService service = new BlacklistService(mapper);

        assertFalse(service.add("zhilian", BlacklistService.TYPE_JOB, "全栈"));
        verify(mapper, never()).insert(any(BlacklistEntity.class));
    }
}
