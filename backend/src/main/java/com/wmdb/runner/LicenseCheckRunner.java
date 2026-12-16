package com.wmdb.runner;

import com.wmdb.license.LicenseService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

/**
 * 启动时打印授权状态。
 * <p>
 * 授权无效或过期时只记录日志并按社区版运行，绝不中断启动，避免客户的生产审批流因授权问题整体停摆。
 * </p>
 */
@Slf4j
@Component
public class LicenseCheckRunner implements CommandLineRunner {

    private final LicenseService licenseService;

    public LicenseCheckRunner(LicenseService licenseService) {
        this.licenseService = licenseService;
    }

    @Override
    public void run(String... args) {
        log.info("====== 授权状态：{}（{}），安装标识 {} ======",
                licenseService.currentEdition().getDisplayName(),
                licenseService.currentState(),
                licenseService.getInstallationId());
    }
}
