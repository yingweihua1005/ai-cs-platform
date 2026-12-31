package com.ai.agent.intent.v2;

import com.ai.config.AiCsProperties;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 独立加载受信配置验证目录、协议及历史指针。不创建模拟模型或工具。 */
class DomainCatalogTest {
    /** AT-CAT-01：加入新领域后，提示、补槽、证据、角色以及跨实例接续都使用新配置。 */
    @Test
    void thirdDomainControlsTheWholeRoute() {
        var catalog = new DomainCatalog(DomainTestConfig.load("domain-delivery.yml"));
        var entry = catalog.require("DELIVERY");
        assertEquals("delivery-agent", entry.role().name());
        assertTrue(entry.role().prompt().contains("物流领域子 Agent"));
        assertTrue(catalog.choices().containsAll(List.of("ORDER", "TICKET", "DELIVERY", "GENERAL")));
        assertEquals("DELIVERY", RouteDecision.parse(ask(), catalog).domain());
        var state = new RouteSnapshot(2, "DELIVERY", entry.field(), null, 100, 0, entry.contract(), null);
        var other = new DomainCatalog(DomainTestConfig.load("domain-delivery.yml"));
        assertEquals(state, RouteSnapshot.decode(state.encode(), 1, other));
    }

    /** AT-SEM-06：真实测试端点同时使用分段编号和 13 位编号。 */
    @Test
    void longTicketIsNeverTruncated() {
        var catalog = new DomainCatalog(DomainTestConfig.load());
        String value = "TKT-" + "1".repeat(13);
        var evidence = new RouteEvidence(value, catalog);
        assertEquals(List.of(value), evidence.candidates("TICKET"));
        assertTrue(evidence.candidates("ORDER").isEmpty());
        assertFalse(new RouteEvidence(value + "0", catalog).hasEntities());
    }

    /** AT-DELEGATE-02：授权集合变化使旧焦点失效，重叠权限启动失败。 */
    @Test
    void readContractsArePartOfTheAuthorization() {
        var properties = DomainTestConfig.load();
        var original = new DomainCatalog(properties);
        var extra = new AiCsProperties.Agent.ReadContract();
        extra.setClient("shipments");
        extra.setField("orderId");
        extra.setReceiptId("orderNo");
        extra.setReceiptStatus("orderStatus");
        properties.getAgent().getDomains().get("order").setAdditionalReads(List.of(extra));
        var expanded = new DomainCatalog(properties);
        assertEquals(2, expanded.require("ORDER").reads().size());
        assertNotEquals(original.contract("ORDER"), expanded.contract("ORDER"));
        extra.setClient(original.require("ORDER").client());
        assertThrows(IllegalStateException.class, () -> new DomainCatalog(properties));
    }

    /** AT-CAT-02：不允许静默覆盖、保留值、畸形规则、重复契约或缺少必要参数。 */
    @Test
    void invalidConfigCannotBePublished() {
        invalid(d -> d.setAgentId("ticket-agent"));
        invalid(d -> d.setAgentId("main"));
        invalid(d -> d.setField("ticketNo"));
        invalid(d -> d.setField("callerToken"));
        invalid(d -> d.setReceiptStatus(d.getReceiptId()));
        invalid(d -> d.setIdPattern("["));
        invalid(d -> d.setIdPattern(".*"));
        invalid(d -> d.setPrompt(" "));
        var properties = DomainTestConfig.load();
        var domains = properties.getAgent().getDomains();
        domains.put("ORDER", domains.get("order"));
        assertThrows(IllegalStateException.class, () -> new DomainCatalog(properties));
        domains.values().forEach(d -> d.setEnabled(false));
        assertThrows(IllegalStateException.class, () -> new DomainCatalog(properties));
    }

    /** AT-CAT-03：同一编号同时符合两个领域时，两边都不允许读取。 */
    @Test
    void overlappingIdentifiersDoNotGrantAccess() {
        var properties = DomainTestConfig.load("domain-delivery.yml");
        properties.getAgent().getDomains().get("delivery").setIdPattern("[A-Z][0-9]{3}");
        var evidence = new RouteEvidence("帮我查 A100", new DomainCatalog(properties));
        assertTrue(evidence.candidates("DELIVERY").isEmpty());
        assertTrue(evidence.candidates("ORDER").isEmpty());
        assertTrue(evidence.hasEntities());
    }

    /** AT-CAT-04：原客户端变更、停用或换了字段后，待补与已有焦点都不能继续授权。 */
    @Test
    void staleContractAndDisabledDomainLoseAuthority() {
        var properties = DomainTestConfig.load("domain-delivery.yml");
        var catalog = new DomainCatalog(properties);
        var spec = properties.getAgent().getDomains().get("delivery");
        String version = catalog.contract("DELIVERY");
        var pending = new RouteSnapshot(2, "DELIVERY", spec.getField(), null, 100, 0, version, null);
        var focus = new RouteSnapshot(2, "DELIVERY", null, 10L, 100, 2, version, "E1");
        spec.setClient("other-source");
        var moved = new DomainCatalog(properties);
        assertNull(RouteSnapshot.decode(pending.encode(), 1, moved));
        assertNull(RouteSnapshot.decode(focus.encode(), 1, moved));
        spec.setEnabled(false);
        var disabled = new DomainCatalog(properties);
        assertFalse(disabled.choices().contains("DELIVERY"));
        assertThrows(RouteDecision.RejectedException.class, () -> RouteDecision.parse(ask(), disabled));
        assertNull(RouteSnapshot.decode(focus.encode(), 1, disabled));
        assertNull(RouteSnapshot.decode(pending.encode(), 1, disabled));
    }

    /** 用现有 YAML 单独改变一项，保证其余配置不会掩盖错误。 */
    private void invalid(Consumer<AiCsProperties.Agent.Domain> mutation) {
        var properties = DomainTestConfig.load();
        mutation.accept(properties.getAgent().getDomains().get("order"));
        assertThrows(IllegalStateException.class, () -> new DomainCatalog(properties));
    }

    /** @return 结构化协议输入，验证可用领域和排除边界。 */
    private Map<String, Object> ask() {
        return Map.of("domain", "DELIVERY", "action", "DETAIL", "relation", "SWITCH",
                "binding", "", "evidence", List.of("C2"), "exclude", List.of("TICKET"));
    }
}
