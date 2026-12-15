package com.hengde.api.init;

import com.alibaba.excel.EasyExcel;
import com.hengde.common.qrcode.BarcodeUtil;
import com.hengde.common.qrcode.QrCodeUtil;
import com.hengde.honor.service.CertificatePdfRenderer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;

/** 在应用就绪前一次性初始化文档库。只用固定的小样本，不访问数据库、存储或请求上下文。 */
@Slf4j
@Component
public class DocumentWarmup implements ApplicationRunner {
    private CertificatePdfRenderer renderer;

    @Autowired
    public void setRenderer(CertificatePdfRenderer renderer) {
        this.renderer = renderer;
    }

    @Override
    public void run(ApplicationArguments args) {
        long start = System.nanoTime();
        try {
            var out = new ByteArrayOutputStream();
            EasyExcel.write(out).head(List.of(List.of("编号"))).sheet("预热").doWrite(List.of(List.of("1")));
            EasyExcel.read(new ByteArrayInputStream(out.toByteArray())).sheet().doReadSync();
        } catch (RuntimeException e) {
            log.warn("Excel 预热失败，仍可在请求时初始化", e);
        }
        try {
            renderer.warmUp();
        } catch (RuntimeException e) {
            log.warn("PDF 预热失败，仍可在请求时初始化", e);
        }
        try {
            BarcodeUtil.toCode128PngDataUrl("000000", 320, 80);
            QrCodeUtil.toPngDataUrl("warmup", 240);
        } catch (RuntimeException e) {
            log.warn("条码组件预热失败，仍可在请求时初始化", e);
        }
        log.info("文档组件预热耗时 {} ms", (System.nanoTime() - start) / 1_000_000);
    }
}
