package com.wmdb.service;

import com.wmdb.model.DbInstance;
import com.wmdb.model.RoutingPreviewDTO;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 提交工单时是否自动执行的最终判定：路由结果与实例环境双重校验。
 */
class TicketAutoExecuteDecisionTest {

    private static DbInstance inst(String env) {
        DbInstance i = new DbInstance();
        i.setEnv(env);
        return i;
    }

    private static RoutingPreviewDTO preview(Boolean autoExecute) {
        RoutingPreviewDTO dto = new RoutingPreviewDTO();
        dto.setAutoExecute(autoExecute);
        return dto;
    }

    @Test
    void autoExecutesOnlyWhenRoutingSaysSoAndEnvIsNonProd() {
        assertTrue(TicketService.isAutoExecute(preview(true), inst("TEST")));
        assertFalse(TicketService.isAutoExecute(preview(false), inst("TEST")));
        assertFalse(TicketService.isAutoExecute(preview(null), inst("TEST")));
        assertFalse(TicketService.isAutoExecute(null, inst("TEST")));
    }

    @Test
    void productionIsNeverAutoExecuted() {
        assertFalse(TicketService.isAutoExecute(preview(true), inst("PROD")));
        assertFalse(TicketService.isAutoExecute(preview(true), inst(null)));
        assertFalse(TicketService.isAutoExecute(preview(true), null));
    }
}
