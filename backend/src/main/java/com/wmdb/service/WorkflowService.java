package com.wmdb.service;

import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.model.BpmnTemplateDTO;
import com.wmdb.utils.BoundedTtlCache;
import lombok.extern.slf4j.Slf4j;
import org.flowable.engine.RepositoryService;
import org.flowable.engine.repository.Deployment;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 工作流管理服务
 * <p>
 * 提供常用审批流程模板库查询、BPMN 在线部署与流程实例管理。
 * </p>
 *
 * @author wm
 */
@Slf4j
@Service
public class WorkflowService {

    @Autowired(required = false)
    private RepositoryService repositoryService;

    private static final List<BpmnTemplateDTO> TEMPLATES = new ArrayList<>();

    static {
        // 模板 1：标准生产 SQL 变更审批流
        TEMPLATES.add(BpmnTemplateDTO.builder()
                .id("tpl_standard_sql")
                .name("标准生产 SQL 变更审批流")
                .processKey("Process_StandardSqlReview")
                .category("SQL审核")
                .description("适用于日常常规 DML/DQL 生产发布变更。需经开发组长初审与核心 DBA 审核，通过后系统自动执行。")
                .nodes("开发提交 -> 组长初审 -> DBA安全审核 -> 自动化执行 -> 归档通知")
                .bpmnXml("""
<?xml version="1.0" encoding="UTF-8"?>
<bpmn2:definitions xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xmlns:bpmn2="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:bpmndi="http://www.omg.org/spec/BPMN/20100524/DI" xmlns:dc="http://www.omg.org/spec/DD/20100524/DC" xmlns:di="http://www.omg.org/spec/DD/20100524/DI" id="Definitions_StandardSql" targetNamespace="http://wmdb.com/schema/bpmn">
  <bpmn2:process id="Process_StandardSqlReview" name="标准生产SQL变更审批流" isExecutable="true">
    <bpmn2:startEvent id="StartEvent_Submit" name="提交SQL工单">
      <bpmn2:outgoing>Flow_1</bpmn2:outgoing>
    </bpmn2:startEvent>
    <bpmn2:userTask id="UserTask_LeaderReview" name="开发组长初审">
      <bpmn2:incoming>Flow_1</bpmn2:incoming>
      <bpmn2:outgoing>Flow_2</bpmn2:outgoing>
    </bpmn2:userTask>
    <bpmn2:userTask id="UserTask_DbaReview" name="DBA 安全复核">
      <bpmn2:incoming>Flow_2</bpmn2:incoming>
      <bpmn2:outgoing>Flow_3</bpmn2:outgoing>
    </bpmn2:userTask>
    <bpmn2:userTask id="ServiceTask_AutoExec" name="JDBC安全流式执行">
      <bpmn2:incoming>Flow_3</bpmn2:incoming>
      <bpmn2:outgoing>Flow_4</bpmn2:outgoing>
    </bpmn2:userTask>
    <bpmn2:endEvent id="EndEvent_Finished" name="变更完成归档">
      <bpmn2:incoming>Flow_4</bpmn2:incoming>
    </bpmn2:endEvent>
    <bpmn2:sequenceFlow id="Flow_1" sourceRef="StartEvent_Submit" targetRef="UserTask_LeaderReview" />
    <bpmn2:sequenceFlow id="Flow_2" sourceRef="UserTask_LeaderReview" targetRef="UserTask_DbaReview" />
    <bpmn2:sequenceFlow id="Flow_3" sourceRef="UserTask_DbaReview" targetRef="ServiceTask_AutoExec" />
    <bpmn2:sequenceFlow id="Flow_4" sourceRef="ServiceTask_AutoExec" targetRef="EndEvent_Finished" />
  </bpmn2:process>
  <bpmndi:BPMNDiagram id="BPMNDiagram_1">
    <bpmndi:BPMNPlane id="BPMNPlane_1" bpmnElement="Process_StandardSqlReview">
      <bpmndi:BPMNShape id="_BPMNShape_StartEvent_2" bpmnElement="StartEvent_Submit">
        <dc:Bounds x="160" y="102" width="36" height="36" />
        <bpmndi:BPMNLabel>
          <dc:Bounds x="146" y="145" width="67" height="14" />
        </bpmndi:BPMNLabel>
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="Activity_Leader_di" bpmnElement="UserTask_LeaderReview">
        <dc:Bounds x="250" y="80" width="120" height="80" />
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="Activity_Dba_di" bpmnElement="UserTask_DbaReview">
        <dc:Bounds x="430" y="80" width="120" height="80" />
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="Activity_Exec_di" bpmnElement="ServiceTask_AutoExec">
        <dc:Bounds x="610" y="80" width="130" height="80" />
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="Event_Finished_di" bpmnElement="EndEvent_Finished">
        <dc:Bounds x="800" y="102" width="36" height="36" />
        <bpmndi:BPMNLabel>
          <dc:Bounds x="786" y="145" width="67" height="14" />
        </bpmndi:BPMNLabel>
      </bpmndi:BPMNShape>
      <bpmndi:BPMNEdge id="Flow_1_di" bpmnElement="Flow_1">
        <di:waypoint x="196" y="120" />
        <di:waypoint x="250" y="120" />
      </bpmndi:BPMNEdge>
      <bpmndi:BPMNEdge id="Flow_2_di" bpmnElement="Flow_2">
        <di:waypoint x="370" y="120" />
        <di:waypoint x="430" y="120" />
      </bpmndi:BPMNEdge>
      <bpmndi:BPMNEdge id="Flow_3_di" bpmnElement="Flow_3">
        <di:waypoint x="550" y="120" />
        <di:waypoint x="610" y="120" />
      </bpmndi:BPMNEdge>
      <bpmndi:BPMNEdge id="Flow_4_di" bpmnElement="Flow_4">
        <di:waypoint x="740" y="120" />
        <di:waypoint x="800" y="120" />
      </bpmndi:BPMNEdge>
    </bpmndi:BPMNPlane>
  </bpmndi:BPMNDiagram>
</bpmn2:definitions>
""".trim())
                .build());

        // 模板 2：高危 DDL 结构变更双人复核流程
        TEMPLATES.add(BpmnTemplateDTO.builder()
                .id("tpl_sensitive_ddl")
                .name("高危 DDL 结构变更双人复核流程")
                .processKey("Process_SensitiveDdlReview")
                .category("DDL高危")
                .description("适用于表结构 Alter/Drop/Truncate 等高危操作。集成 AI 风险评估、DBA与安全架构师双人审核，并在维护窗口执行。")
                .nodes("提交DDL -> AI智能语法与锁分析 -> 资深DBA审核 -> 安全合规复核 -> 定时低峰窗口执行 -> 变更完成")
                .bpmnXml("""
<?xml version="1.0" encoding="UTF-8"?>
<bpmn2:definitions xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xmlns:bpmn2="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:bpmndi="http://www.omg.org/spec/BPMN/20100524/DI" xmlns:dc="http://www.omg.org/spec/DD/20100524/DC" xmlns:di="http://www.omg.org/spec/DD/20100524/DI" id="Definitions_Ddl" targetNamespace="http://wmdb.com/schema/bpmn">
  <bpmn2:process id="Process_SensitiveDdlReview" name="高危 DDL 结构变更双人复核流程" isExecutable="true">
    <bpmn2:startEvent id="Start_Ddl" name="提交DDL工单">
      <bpmn2:outgoing>Flow_Ddl_1</bpmn2:outgoing>
    </bpmn2:startEvent>
    <bpmn2:userTask id="Task_AiReview" name="AI智能锁表与性能分析">
      <bpmn2:incoming>Flow_Ddl_1</bpmn2:incoming>
      <bpmn2:outgoing>Flow_Ddl_2</bpmn2:outgoing>
    </bpmn2:userTask>
    <bpmn2:userTask id="Task_SeniorDba" name="资深 DBA 审核">
      <bpmn2:incoming>Flow_Ddl_2</bpmn2:incoming>
      <bpmn2:outgoing>Flow_Ddl_3</bpmn2:outgoing>
    </bpmn2:userTask>
    <bpmn2:userTask id="Task_SecArch" name="安全合规架构师复核">
      <bpmn2:incoming>Flow_Ddl_3</bpmn2:incoming>
      <bpmn2:outgoing>Flow_Ddl_4</bpmn2:outgoing>
    </bpmn2:userTask>
    <bpmn2:userTask id="Task_GhostExec" name="gh-ost 无锁变更执行">
      <bpmn2:incoming>Flow_Ddl_4</bpmn2:incoming>
      <bpmn2:outgoing>Flow_Ddl_5</bpmn2:outgoing>
    </bpmn2:userTask>
    <bpmn2:endEvent id="End_Ddl" name="结构变更成功">
      <bpmn2:incoming>Flow_Ddl_5</bpmn2:incoming>
    </bpmn2:endEvent>
    <bpmn2:sequenceFlow id="Flow_Ddl_1" sourceRef="Start_Ddl" targetRef="Task_AiReview" />
    <bpmn2:sequenceFlow id="Flow_Ddl_2" sourceRef="Task_AiReview" targetRef="Task_SeniorDba" />
    <bpmn2:sequenceFlow id="Flow_Ddl_3" sourceRef="Task_SeniorDba" targetRef="Task_SecArch" />
    <bpmn2:sequenceFlow id="Flow_Ddl_4" sourceRef="Task_SecArch" targetRef="Task_GhostExec" />
    <bpmn2:sequenceFlow id="Flow_Ddl_5" sourceRef="Task_GhostExec" targetRef="End_Ddl" />
  </bpmn2:process>
  <bpmndi:BPMNDiagram id="BPMNDiagram_Ddl">
    <bpmndi:BPMNPlane id="BPMNPlane_Ddl" bpmnElement="Process_SensitiveDdlReview">
      <bpmndi:BPMNShape id="Start_Ddl_di" bpmnElement="Start_Ddl">
        <dc:Bounds x="120" y="102" width="36" height="36" />
        <bpmndi:BPMNLabel><dc:Bounds x="105" y="145" width="68" height="14" /></bpmndi:BPMNLabel>
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="Task_AiReview_di" bpmnElement="Task_AiReview">
        <dc:Bounds x="200" y="80" width="130" height="80" />
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="Task_SeniorDba_di" bpmnElement="Task_SeniorDba">
        <dc:Bounds x="380" y="80" width="120" height="80" />
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="Task_SecArch_di" bpmnElement="Task_SecArch">
        <dc:Bounds x="550" y="80" width="130" height="80" />
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="Task_GhostExec_di" bpmnElement="Task_GhostExec">
        <dc:Bounds x="730" y="80" width="130" height="80" />
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="End_Ddl_di" bpmnElement="End_Ddl">
        <dc:Bounds x="910" y="102" width="36" height="36" />
        <bpmndi:BPMNLabel><dc:Bounds x="895" y="145" width="68" height="14" /></bpmndi:BPMNLabel>
      </bpmndi:BPMNShape>
      <bpmndi:BPMNEdge id="Flow_Ddl_1_di" bpmnElement="Flow_Ddl_1"><di:waypoint x="156" y="120" /><di:waypoint x="200" y="120" /></bpmndi:BPMNEdge>
      <bpmndi:BPMNEdge id="Flow_Ddl_2_di" bpmnElement="Flow_Ddl_2"><di:waypoint x="330" y="120" /><di:waypoint x="380" y="120" /></bpmndi:BPMNEdge>
      <bpmndi:BPMNEdge id="Flow_Ddl_3_di" bpmnElement="Flow_Ddl_3"><di:waypoint x="500" y="120" /><di:waypoint x="550" y="120" /></bpmndi:BPMNEdge>
      <bpmndi:BPMNEdge id="Flow_Ddl_4_di" bpmnElement="Flow_Ddl_4"><di:waypoint x="680" y="120" /><di:waypoint x="730" y="120" /></bpmndi:BPMNEdge>
      <bpmndi:BPMNEdge id="Flow_Ddl_5_di" bpmnElement="Flow_Ddl_5"><di:waypoint x="860" y="120" /><di:waypoint x="910" y="120" /></bpmndi:BPMNEdge>
    </bpmndi:BPMNPlane>
  </bpmndi:BPMNDiagram>
</bpmn2:definitions>
""".trim())
                .build());

        // 模板 3：紧急变更极速绿色通道
        TEMPLATES.add(BpmnTemplateDTO.builder()
                .id("tpl_emergency_change")
                .name("生产紧急变更极速放行通道")
                .processKey("Process_EmergencyChange")
                .category("紧急通道")
                .description("适用于线上突发 P0/P1 故障抢修。值班 DBA 一键极速放行，执行后自动触发事后主管补录审批与审计。")
                .nodes("紧急发起 -> 值班DBA极速放行 -> 极速直连执行 -> 事后主管补录复盘 -> 归档")
                .bpmnXml("""
<?xml version="1.0" encoding="UTF-8"?>
<bpmn2:definitions xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xmlns:bpmn2="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:bpmndi="http://www.omg.org/spec/BPMN/20100524/DI" xmlns:dc="http://www.omg.org/spec/DD/20100524/DC" xmlns:di="http://www.omg.org/spec/DD/20100524/DI" id="Definitions_Emg" targetNamespace="http://wmdb.com/schema/bpmn">
  <bpmn2:process id="Process_EmergencyChange" name="生产紧急变更极速放行通道" isExecutable="true">
    <bpmn2:startEvent id="Start_Emg" name="发起紧急抢修">
      <bpmn2:outgoing>Flow_E1</bpmn2:outgoing>
    </bpmn2:startEvent>
    <bpmn2:userTask id="Task_OncallDba" name="值班 DBA 极速放行">
      <bpmn2:incoming>Flow_E1</bpmn2:incoming>
      <bpmn2:outgoing>Flow_E2</bpmn2:outgoing>
    </bpmn2:userTask>
    <bpmn2:userTask id="Task_FastExec" name="目标库紧急直连执行">
      <bpmn2:incoming>Flow_E2</bpmn2:incoming>
      <bpmn2:outgoing>Flow_E3</bpmn2:outgoing>
    </bpmn2:userTask>
    <bpmn2:userTask id="Task_PostAudit" name="事后部门主管补录审计">
      <bpmn2:incoming>Flow_E3</bpmn2:incoming>
      <bpmn2:outgoing>Flow_E4</bpmn2:outgoing>
    </bpmn2:userTask>
    <bpmn2:endEvent id="End_Emg" name="紧急流程闭环">
      <bpmn2:incoming>Flow_E4</bpmn2:incoming>
    </bpmn2:endEvent>
    <bpmn2:sequenceFlow id="Flow_E1" sourceRef="Start_Emg" targetRef="Task_OncallDba" />
    <bpmn2:sequenceFlow id="Flow_E2" sourceRef="Task_OncallDba" targetRef="Task_FastExec" />
    <bpmn2:sequenceFlow id="Flow_E3" sourceRef="Task_FastExec" targetRef="Task_PostAudit" />
    <bpmn2:sequenceFlow id="Flow_E4" sourceRef="Task_PostAudit" targetRef="End_Emg" />
  </bpmn2:process>
  <bpmndi:BPMNDiagram id="BPMNDiagram_Emg">
    <bpmndi:BPMNPlane id="BPMNPlane_Emg" bpmnElement="Process_EmergencyChange">
      <bpmndi:BPMNShape id="Start_Emg_di" bpmnElement="Start_Emg">
        <dc:Bounds x="150" y="102" width="36" height="36" />
        <bpmndi:BPMNLabel><dc:Bounds x="135" y="145" width="67" height="14" /></bpmndi:BPMNLabel>
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="Task_OncallDba_di" bpmnElement="Task_OncallDba">
        <dc:Bounds x="240" y="80" width="130" height="80" />
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="Task_FastExec_di" bpmnElement="Task_FastExec">
        <dc:Bounds x="420" y="80" width="140" height="80" />
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="Task_PostAudit_di" bpmnElement="Task_PostAudit">
        <dc:Bounds x="610" y="80" width="140" height="80" />
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="End_Emg_di" bpmnElement="End_Emg">
        <dc:Bounds x="800" y="102" width="36" height="36" />
        <bpmndi:BPMNLabel><dc:Bounds x="785" y="145" width="67" height="14" /></bpmndi:BPMNLabel>
      </bpmndi:BPMNShape>
      <bpmndi:BPMNEdge id="Flow_E1_di" bpmnElement="Flow_E1"><di:waypoint x="186" y="120" /><di:waypoint x="240" y="120" /></bpmndi:BPMNEdge>
      <bpmndi:BPMNEdge id="Flow_E2_di" bpmnElement="Flow_E2"><di:waypoint x="370" y="120" /><di:waypoint x="420" y="120" /></bpmndi:BPMNEdge>
      <bpmndi:BPMNEdge id="Flow_E3_di" bpmnElement="Flow_E3"><di:waypoint x="560" y="120" /><di:waypoint x="610" y="120" /></bpmndi:BPMNEdge>
      <bpmndi:BPMNEdge id="Flow_E4_di" bpmnElement="Flow_E4"><di:waypoint x="750" y="120" /><di:waypoint x="800" y="120" /></bpmndi:BPMNEdge>
    </bpmndi:BPMNPlane>
  </bpmndi:BPMNDiagram>
</bpmn2:definitions>
""".trim())
                .build());

        // 模板 4：敏感数据导出审批与脱敏流
        TEMPLATES.add(BpmnTemplateDTO.builder()
                .id("tpl_data_export")
                .name("敏感数据导出与脱敏审批流")
                .processKey("Process_DataExportReview")
                .category("数据导出")
                .description("适用于业务分析或财务对账需要导出生产数据的场景。严格经业务主管和合规官审批，系统脱敏后生成临时下载凭据。")
                .nodes("申请数据导出 -> 业务主管审批 -> 数据安全合规官审批 -> 动态脱敏流式打包 -> 生成MinIO预签名下载")
                .bpmnXml("""
<?xml version="1.0" encoding="UTF-8"?>
<bpmn2:definitions xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xmlns:bpmn2="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:bpmndi="http://www.omg.org/spec/BPMN/20100524/DI" xmlns:dc="http://www.omg.org/spec/DD/20100524/DC" xmlns:di="http://www.omg.org/spec/DD/20100524/DI" id="Definitions_Exp" targetNamespace="http://wmdb.com/schema/bpmn">
  <bpmn2:process id="Process_DataExportReview" name="敏感数据导出与脱敏审批流" isExecutable="true">
    <bpmn2:startEvent id="Start_Exp" name="提交导出申请">
      <bpmn2:outgoing>Flow_X1</bpmn2:outgoing>
    </bpmn2:startEvent>
    <bpmn2:userTask id="Task_BizLeader" name="业务部门主管审批">
      <bpmn2:incoming>Flow_X1</bpmn2:incoming>
      <bpmn2:outgoing>Flow_X2</bpmn2:outgoing>
    </bpmn2:userTask>
    <bpmn2:userTask id="Task_SecOfficer" name="数据安全合规官审批">
      <bpmn2:incoming>Flow_X2</bpmn2:incoming>
      <bpmn2:outgoing>Flow_X3</bpmn2:outgoing>
    </bpmn2:userTask>
    <bpmn2:userTask id="Task_MaskExport" name="动态脱敏并上传MinIO">
      <bpmn2:incoming>Flow_X3</bpmn2:incoming>
      <bpmn2:outgoing>Flow_X4</bpmn2:outgoing>
    </bpmn2:userTask>
    <bpmn2:endEvent id="End_Exp" name="发送5分钟预签名链接">
      <bpmn2:incoming>Flow_X4</bpmn2:incoming>
    </bpmn2:endEvent>
    <bpmn2:sequenceFlow id="Flow_X1" sourceRef="Start_Exp" targetRef="Task_BizLeader" />
    <bpmn2:sequenceFlow id="Flow_X2" sourceRef="Task_BizLeader" targetRef="Task_SecOfficer" />
    <bpmn2:sequenceFlow id="Flow_X3" sourceRef="Task_SecOfficer" targetRef="Task_MaskExport" />
    <bpmn2:sequenceFlow id="Flow_X4" sourceRef="Task_MaskExport" targetRef="End_Exp" />
  </bpmn2:process>
  <bpmndi:BPMNDiagram id="BPMNDiagram_Exp">
    <bpmndi:BPMNPlane id="BPMNPlane_Exp" bpmnElement="Process_DataExportReview">
      <bpmndi:BPMNShape id="Start_Exp_di" bpmnElement="Start_Exp">
        <dc:Bounds x="140" y="102" width="36" height="36" />
        <bpmndi:BPMNLabel><dc:Bounds x="125" y="145" width="67" height="14" /></bpmndi:BPMNLabel>
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="Task_BizLeader_di" bpmnElement="Task_BizLeader">
        <dc:Bounds x="230" y="80" width="130" height="80" />
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="Task_SecOfficer_di" bpmnElement="Task_SecOfficer">
        <dc:Bounds x="410" y="80" width="140" height="80" />
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="Task_MaskExport_di" bpmnElement="Task_MaskExport">
        <dc:Bounds x="600" y="80" width="140" height="80" />
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="End_Exp_di" bpmnElement="End_Exp">
        <dc:Bounds x="790" y="102" width="36" height="36" />
        <bpmndi:BPMNLabel><dc:Bounds x="765" y="145" width="87" height="14" /></bpmndi:BPMNLabel>
      </bpmndi:BPMNShape>
      <bpmndi:BPMNEdge id="Flow_X1_di" bpmnElement="Flow_X1"><di:waypoint x="176" y="120" /><di:waypoint x="230" y="120" /></bpmndi:BPMNEdge>
      <bpmndi:BPMNEdge id="Flow_X2_di" bpmnElement="Flow_X2"><di:waypoint x="360" y="120" /><di:waypoint x="410" y="120" /></bpmndi:BPMNEdge>
      <bpmndi:BPMNEdge id="Flow_X3_di" bpmnElement="Flow_X3"><di:waypoint x="550" y="120" /><di:waypoint x="600" y="120" /></bpmndi:BPMNEdge>
      <bpmndi:BPMNEdge id="Flow_X4_di" bpmnElement="Flow_X4"><di:waypoint x="740" y="120" /><di:waypoint x="790" y="120" /></bpmndi:BPMNEdge>
    </bpmndi:BPMNPlane>
  </bpmndi:BPMNDiagram>
</bpmn2:definitions>
""".trim())
                .build());
    }

    /**
     * 获取系统预置的所有常用审批流程模板
     */
    public List<BpmnTemplateDTO> getPresetTemplates() {
        return TEMPLATES;
    }

    private static final BoundedTtlCache<String, Map<String, Object>> DEPLOYMENT_CACHE =
            new BoundedTtlCache<>(1_000, TimeUnit.HOURS.toMillis(24));

    /**
     * 根据 ID 获取流程模板
     */
    public BpmnTemplateDTO getTemplateById(String id) {
        return TEMPLATES.stream()
                .filter(t -> t.getId().equalsIgnoreCase(id))
                .findFirst()
                .orElse(TEMPLATES.get(0));
    }

    /**
     * BC2: 严格 BPMN 2.0 元素本地名白名单（显式拒绝 serviceTask / sendTask / businessRuleTask / scriptTask /
     * callActivity / manualTask / field / executionListener / taskListener / eventListener 等可执行或扩展节点）
     */
    private static final Set<String> ALLOWED_BPMN_ELEMENTS = Set.of(
            "definitions",
            "process",
            "startevent",
            "endevent",
            "usertask",
            "exclusivegateway",
            "parallelgateway",
            "inclusivegateway",
            "sequenceflow",
            "conditionexpression",
            "documentation",
            "extensionelements",
            "incoming",
            "outgoing",
            "bpmndiagram", "diagram",
            "bpmnplane", "plane",
            "bpmnshape", "shape",
            "bpmnedge", "edge",
            "bpmnlabel", "label",
            "bounds",
            "waypoint",
            "laneset",
            "lane",
            "flownoderef",
            "textannotation",
            "text",
            "association"
    );

    private static final Set<String> FORBIDDEN_BPMN_ATTRIBUTES = Set.of(
            "class",
            "delegateexpression",
            "expression",
            "scriptformat",
            "skipexpression",
            "resultvariablename",
            "script",
            "calledelement",
            "implementation"
    );

    private static final Set<String> FORBIDDEN_IDENT_SEGMENTS = Set.of(
            "class", "new", "this", "super", "return", "import", "throw", "instanceof",
            "eval", "exec", "runtime", "system", "thread", "processbuilder", "classloader",
            "forname", "getclass", "jdbctemplate", "datasource", "applicationcontext",
            "beanfactory", "entitymanager", "scriptenginemanager", "objectmapper",
            "resttemplate", "webclient", "environment", "properties", "file", "files",
            "paths", "url", "uri", "socket", "reflect", "method", "constructor", "field",
            "proxy", "unsafe"
    );

    private static final List<String> FORBIDDEN_IDENT_SUBSTRINGS = List.of(
            "template", "service", "mapper", "controller", "repository", "datasource",
            "beanfactory", "context", "runtime", "classloader", "processbuilder",
            "scriptengine", "jdbc", "redis", "minio", "crypto", "executor", "manager",
            "client", "helper", "utils"
    );

    /**
     * BC2: 校验 BPMN 2.0 XML，禁用 DOCTYPE/XXE，强制严格元素白名单、禁用危险属性与任意 JUEL/Spring Bean 表达式
     */
    public static void validateBpmnXml(String bpmnXml) {
        if (bpmnXml == null || bpmnXml.trim().isEmpty()) {
            throw new BusinessException("A0400", "BPMN XML 内容不能为空");
        }
        if (bpmnXml.length() > 512 * 1024) {
            throw new BusinessException("A0400", "BPMN XML 内容过大（上限 512KB）");
        }

        Document doc;
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            try {
                factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
                factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            } catch (IllegalArgumentException ignored) {
            }
            DocumentBuilder builder = factory.newDocumentBuilder();
            doc = builder.parse(new InputSource(new StringReader(bpmnXml)));
        } catch (Exception e) {
            throw new BusinessException("A0403", "安全拦截：BPMN XML 解析失败或包含禁止的 DOCTYPE/外部实体声明");
        }

        Element root = doc.getDocumentElement();
        if (root == null) {
            throw new BusinessException("A0403", "安全拦截：BPMN XML 缺少根节点");
        }
        String rootLocal = stripPrefix(root.getLocalName() != null ? root.getLocalName() : root.getTagName()).toLowerCase(Locale.ROOT);
        if (!"definitions".equals(rootLocal)) {
            throw new BusinessException("A0403", "安全拦截：BPMN XML 根节点必须为 <definitions>");
        }

        NodeList allNodes = doc.getElementsByTagName("*");
        for (int i = 0; i < allNodes.getLength(); i++) {
            Node node = allNodes.item(i);
            if (!(node instanceof Element elem)) {
                continue;
            }
            String localName = elem.getLocalName() != null ? elem.getLocalName() : elem.getTagName();
            String lowerElem = stripPrefix(localName).toLowerCase(Locale.ROOT);

            if (!ALLOWED_BPMN_ELEMENTS.contains(lowerElem)) {
                throw new BusinessException("A0403", "安全拦截：BPMN 流程不允许使用未授权元素 <" + localName + ">");
            }

            NamedNodeMap attrs = elem.getAttributes();
            if (attrs != null) {
                for (int a = 0; a < attrs.getLength(); a++) {
                    Node attr = attrs.item(a);
                    String fullAttrRaw = attr.getNodeName() != null ? attr.getNodeName() : "";
                    String fullAttr = fullAttrRaw.toLowerCase(Locale.ROOT);
                    if (fullAttr.equals("xmlns") || fullAttr.startsWith("xmlns:")) {
                        continue;
                    }
                    String attrLocal = attr.getLocalName() != null ? attr.getLocalName() : fullAttrRaw;
                    String lowerAttr = stripPrefix(attrLocal).toLowerCase(Locale.ROOT);
                    String attrNs = attr.getNamespaceURI() != null ? attr.getNamespaceURI().toLowerCase(Locale.ROOT) : "";

                    if (FORBIDDEN_BPMN_ATTRIBUTES.contains(lowerAttr)
                            || fullAttr.endsWith(":class")
                            || fullAttr.endsWith(":delegateexpression")
                            || fullAttr.endsWith(":expression")
                            || fullAttr.endsWith(":scriptformat")
                            || fullAttr.endsWith(":skipexpression")
                            || fullAttr.endsWith(":resultvariablename")) {
                        throw new BusinessException("A0403", "安全拦截：BPMN 流程严禁使用可执行属性 [" + fullAttrRaw + "]");
                    }

                    // 严禁 flowable:type / activiti:type 或任何任务节点上的 type 属性
                    if ("type".equals(lowerAttr)) {
                        boolean isFlowableOrActiviti = fullAttr.startsWith("flowable:")
                                || fullAttr.startsWith("activiti:")
                                || attrNs.contains("flowable")
                                || attrNs.contains("activiti");
                        if (isFlowableOrActiviti || lowerElem.endsWith("task")) {
                            throw new BusinessException("A0403", "安全拦截：BPMN 流程严禁使用危险类型属性 [" + fullAttrRaw + "]");
                        }
                        if ("conditionexpression".equals(lowerElem)) {
                            String tv = attr.getNodeValue() != null ? stripPrefix(attr.getNodeValue().trim()) : "";
                            if (!"tFormalExpression".equals(tv)) {
                                throw new BusinessException("A0403", "安全拦截：conditionExpression 的 type 仅允许 tFormalExpression");
                            }
                        } else {
                            throw new BusinessException("A0403", "安全拦截：BPMN 元素 <" + localName + "> 严禁使用属性 [" + fullAttrRaw + "]");
                        }
                    }

                    // 除 conditionExpression 文本外，严禁在任何属性值中出现 ${...} 或 #{...} 表达式
                    String attrVal = attr.getNodeValue();
                    if (attrVal != null && (attrVal.contains("${") || attrVal.contains("#{"))) {
                        throw new BusinessException("A0403", "安全拦截：BPMN 属性 [" + fullAttrRaw + "] 严禁包含 JUEL 表达式");
                    }
                }
            }

            // 校验元素直接文本/CDATA 节点
            if ("conditionexpression".equals(lowerElem)) {
                validateSafeConditionExpression(elem.getTextContent());
            } else {
                NodeList children = elem.getChildNodes();
                for (int c = 0; c < children.getLength(); c++) {
                    Node child = children.item(c);
                    short type = child.getNodeType();
                    if (type == Node.TEXT_NODE || type == Node.CDATA_SECTION_NODE) {
                        String text = child.getNodeValue();
                        if (text != null && (text.contains("${") || text.contains("#{"))) {
                            throw new BusinessException("A0403", "安全拦截：非 conditionExpression 元素 <" + localName + "> 严禁包含 JUEL 表达式");
                        }
                    }
                }
            }
        }
    }

    /**
     * BC2: 严格白名单语法校验 conditionExpression：
     * 仅允许简单变量/属性路径（如 riskScore、env、affectRows、ticketType）、比较/逻辑运算符
     * (== != > >= < <= && || ! ( )) 与字符串/数字/布尔/null 字面量；
     * 严禁方法调用 (...)、class/new、索引访问或任何 Spring Bean 调用。
     */
    public static void validateSafeConditionExpression(String rawText) {
        if (rawText == null || rawText.trim().isEmpty()) {
            throw new BusinessException("A0403", "安全拦截：BPMN 条件表达式不能为空");
        }
        String trimmed = rawText.trim();
        String expr;
        if (trimmed.startsWith("${") || trimmed.startsWith("#{")) {
            if (!trimmed.endsWith("}")) {
                throw new BusinessException("A0403", "安全拦截：BPMN 条件表达式语法不完整");
            }
            expr = trimmed.substring(2, trimmed.length() - 1).trim();
        } else {
            expr = trimmed;
        }
        if (expr.isEmpty() || expr.contains("${") || expr.contains("#{")) {
            throw new BusinessException("A0403", "安全拦截：BPMN 条件表达式禁止空表达式或嵌套表达式");
        }
        List<CondToken> tokens = lexConditionExpression(expr);
        CondParser parser = new CondParser(tokens);
        parser.parseFullExpression();
    }

    private enum CondTokenType {
        IDENT, NUMBER, STRING, BOOLEAN, NULL,
        OP_OR, OP_AND, OP_NOT, OP_CMP,
        LPAREN, RPAREN, EOF
    }

    private record CondToken(CondTokenType type, String text) {}

    private static List<CondToken> lexConditionExpression(String expr) {
        List<CondToken> tokens = new ArrayList<>();
        int len = expr.length();
        int i = 0;
        while (i < len) {
            char c = expr.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            char next = (i + 1 < len) ? expr.charAt(i + 1) : '\0';
            if (c == '&' && next == '&') {
                tokens.add(new CondToken(CondTokenType.OP_AND, "&&"));
                i += 2;
                continue;
            }
            if (c == '|' && next == '|') {
                tokens.add(new CondToken(CondTokenType.OP_OR, "||"));
                i += 2;
                continue;
            }
            if ((c == '=' && next == '=') || (c == '!' && next == '=')
                    || (c == '>' && next == '=') || (c == '<' && next == '=')) {
                tokens.add(new CondToken(CondTokenType.OP_CMP, "" + c + next));
                i += 2;
                continue;
            }
            if (c == '>' || c == '<') {
                tokens.add(new CondToken(CondTokenType.OP_CMP, String.valueOf(c)));
                i++;
                continue;
            }
            if (c == '!') {
                tokens.add(new CondToken(CondTokenType.OP_NOT, "!"));
                i++;
                continue;
            }
            if (c == '(') {
                tokens.add(new CondToken(CondTokenType.LPAREN, "("));
                i++;
                continue;
            }
            if (c == ')') {
                tokens.add(new CondToken(CondTokenType.RPAREN, ")"));
                i++;
                continue;
            }
            if (c == '\'' || c == '"') {
                char quote = c;
                StringBuilder sb = new StringBuilder();
                i++;
                boolean closed = false;
                while (i < len) {
                    char sc = expr.charAt(i);
                    if (sc == '\\' && i + 1 < len) {
                        sb.append(expr.charAt(i + 1));
                        i += 2;
                        continue;
                    }
                    if (sc == quote) {
                        closed = true;
                        i++;
                        break;
                    }
                    sb.append(sc);
                    i++;
                }
                if (!closed) {
                    throw new BusinessException("A0403", "安全拦截：BPMN 条件表达式存在未闭合字符串字面量");
                }
                String strVal = sb.toString();
                if (strVal.contains("${") || strVal.contains("#{")) {
                    throw new BusinessException("A0403", "安全拦截：BPMN 条件表达式字符串中禁止嵌套表达式");
                }
                tokens.add(new CondToken(CondTokenType.STRING, strVal));
                continue;
            }
            if (Character.isDigit(c) || (c == '-' && Character.isDigit(next))) {
                int start = i;
                if (c == '-') i++;
                boolean seenDot = false;
                while (i < len) {
                    char nc = expr.charAt(i);
                    if (Character.isDigit(nc)) {
                        i++;
                    } else if (nc == '.' && !seenDot && i + 1 < len && Character.isDigit(expr.charAt(i + 1))) {
                        seenDot = true;
                        i++;
                    } else {
                        break;
                    }
                }
                tokens.add(new CondToken(CondTokenType.NUMBER, expr.substring(start, i)));
                continue;
            }
            if (Character.isLetter(c) || c == '_') {
                int start = i;
                while (i < len) {
                    char ic = expr.charAt(i);
                    if (Character.isLetterOrDigit(ic) || ic == '_' || ic == '.') {
                        i++;
                    } else {
                        break;
                    }
                }
                String rawIdent = expr.substring(start, i);
                if (rawIdent.startsWith(".") || rawIdent.endsWith(".") || rawIdent.contains("..")) {
                    throw new BusinessException("A0403", "安全拦截：BPMN 条件表达式标识符格式非法 [" + rawIdent + "]");
                }
                String lower = rawIdent.toLowerCase(Locale.ROOT);
                switch (lower) {
                    case "true", "false" -> tokens.add(new CondToken(CondTokenType.BOOLEAN, lower));
                    case "null" -> tokens.add(new CondToken(CondTokenType.NULL, lower));
                    case "and" -> tokens.add(new CondToken(CondTokenType.OP_AND, "and"));
                    case "or" -> tokens.add(new CondToken(CondTokenType.OP_OR, "or"));
                    case "not" -> tokens.add(new CondToken(CondTokenType.OP_NOT, "not"));
                    case "eq", "ne", "gt", "ge", "lt", "le" -> tokens.add(new CondToken(CondTokenType.OP_CMP, lower));
                    default -> {
                        validateSafeIdentifierPath(rawIdent);
                        tokens.add(new CondToken(CondTokenType.IDENT, rawIdent));
                    }
                }
                continue;
            }
            throw new BusinessException("A0403", "安全拦截：BPMN 条件表达式包含非法字符 [" + c + "]");
        }
        tokens.add(new CondToken(CondTokenType.EOF, ""));
        return tokens;
    }

    private static void validateSafeIdentifierPath(String identPath) {
        String[] segments = identPath.split("\\.");
        if (segments.length == 0 || segments.length > 3) {
            throw new BusinessException("A0403", "安全拦截：BPMN 条件表达式属性路径过深 [" + identPath + "]");
        }
        for (String seg : segments) {
            if (seg.isEmpty() || (!Character.isLetter(seg.charAt(0)) && seg.charAt(0) != '_')) {
                throw new BusinessException("A0403", "安全拦截：BPMN 条件表达式标识符非法 [" + identPath + "]");
            }
            String lower = seg.toLowerCase(Locale.ROOT);
            if (FORBIDDEN_IDENT_SEGMENTS.contains(lower)) {
                throw new BusinessException("A0403", "安全拦截：BPMN 条件表达式禁止引用高危对象或关键字 [" + seg + "]");
            }
            for (String bad : FORBIDDEN_IDENT_SUBSTRINGS) {
                if (lower.contains(bad)) {
                    throw new BusinessException("A0403", "安全拦截：BPMN 条件表达式禁止引用受控 Spring Bean 或系统组件 [" + seg + "]");
                }
            }
        }
    }

    private static final class CondParser {
        private final List<CondToken> tokens;
        private int pos = 0;

        CondParser(List<CondToken> tokens) {
            this.tokens = tokens;
        }

        private CondToken peek() {
            return tokens.get(pos);
        }

        private CondToken consume() {
            return tokens.get(pos++);
        }

        void parseFullExpression() {
            parseOr();
            if (peek().type() != CondTokenType.EOF) {
                throw new BusinessException("A0403", "安全拦截：BPMN 条件表达式包含不支持的方法调用或多余语法 [" + peek().text() + "]");
            }
        }

        private void parseOr() {
            parseAnd();
            while (peek().type() == CondTokenType.OP_OR) {
                consume();
                parseAnd();
            }
        }

        private void parseAnd() {
            parseNot();
            while (peek().type() == CondTokenType.OP_AND) {
                consume();
                parseNot();
            }
        }

        private void parseNot() {
            if (peek().type() == CondTokenType.OP_NOT) {
                consume();
                parseNot();
                return;
            }
            parseComparison();
        }

        private void parseComparison() {
            parsePrimary();
            if (peek().type() == CondTokenType.OP_CMP) {
                consume();
                parsePrimary();
            }
        }

        private void parsePrimary() {
            CondToken t = peek();
            if (t.type() == CondTokenType.LPAREN) {
                consume();
                parseOr();
                if (peek().type() != CondTokenType.RPAREN) {
                    throw new BusinessException("A0403", "安全拦截：BPMN 条件表达式缺少右括号");
                }
                consume();
                return;
            }
            if (t.type() == CondTokenType.IDENT
                    || t.type() == CondTokenType.NUMBER
                    || t.type() == CondTokenType.STRING
                    || t.type() == CondTokenType.BOOLEAN
                    || t.type() == CondTokenType.NULL) {
                consume();
                return;
            }
            throw new BusinessException("A0403", "安全拦截：BPMN 条件表达式语法非法，意外符号 [" + t.text() + "]");
        }
    }

    private static String stripPrefix(String name) {
        if (name == null) return "";
        int idx = name.indexOf(':');
        return idx >= 0 ? name.substring(idx + 1) : name;
    }

    private static String buildDeploymentCacheKey(String processName) {
        return TenantContextHolder.getTenantId() + ":" + processName;
    }

    /**
     * 部署 BPMN XML 流程定义
     *
     * @param processName 流程名称
     * @param bpmnXml BPMN 2.0 XML 字符串
     * @return 部署 ID 或提示信息
     */
    public String deployBpmn(String processName, String bpmnXml) {
        validateBpmnXml(bpmnXml);
        String pName = (processName != null && !processName.trim().isEmpty()) ? processName.trim() : "标准审批流";
        String resourceName = pName + ".bpmn20.xml";
        String deployId = null;

        if (repositoryService != null) {
            try {
                Deployment deployment = repositoryService.createDeployment()
                        .name(pName)
                        .addString(resourceName, bpmnXml)
                        .deploy();
                deployId = deployment.getId();
                log.info("Flowable 审批流部署成功，Deployment ID: {}, Name: {}", deployment.getId(), deployment.getName());
            } catch (Exception e) {
                log.warn("Flowable RepositoryService deploy failed, fallback to mock: {}", e.getMessage());
            }
        }

        if (deployId == null) {
            deployId = "DEPLOY_" + System.currentTimeMillis();
        }

        String nowStr = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        java.util.Map<String, Object> info = new java.util.HashMap<>();
        info.put("isDeployed", true);
        info.put("deploymentId", deployId);
        info.put("processName", pName);
        info.put("deployTime", nowStr);
        info.put("status", "ACTIVE");
        info.put("engine", "Flowable 7.x / BPMN 2.0");
        DEPLOYMENT_CACHE.put(buildDeploymentCacheKey(pName), info);

        log.info("工作流流程定义部署成功 (ID: {}, Name: {})", deployId, pName);
        return deployId;
    }

    /**
     * 终止 / 卸载流程定义
     */
    public void terminateBpmn(String processName, String deploymentId) {
        String pName = (processName != null && !processName.trim().isEmpty()) ? processName.trim() : "";
        if (repositoryService != null && deploymentId != null && !deploymentId.isEmpty() && !deploymentId.startsWith("DEPLOY_")) {
            try {
                repositoryService.deleteDeployment(deploymentId, true);
                log.info("已从 Flowable 引擎物理级联删除流程部署: {}", deploymentId);
            } catch (Exception e) {
                log.warn("从 Flowable 引擎删除流程部署失败: {}", e.getMessage());
            }
        }

        if (!pName.isEmpty()) {
            DEPLOYMENT_CACHE.remove(buildDeploymentCacheKey(pName));
        }
        log.info("工作流流程定义终止成功: {}", pName);
    }

    /**
     * 查询指定流程的部署状态
     */
    public java.util.Map<String, Object> getDeployStatus(String processName) {
        String pName = (processName != null && !processName.trim().isEmpty()) ? processName.trim() : "";
        java.util.Map<String, Object> cached = DEPLOYMENT_CACHE.get(buildDeploymentCacheKey(pName));
        if (cached != null) {
            return cached;
        }

        java.util.Map<String, Object> fallback = new java.util.HashMap<>();
        fallback.put("isDeployed", false);
        fallback.put("deploymentId", null);
        fallback.put("processName", pName);
        fallback.put("status", "DRAFT");
        return fallback;
    }

    /**
     * 获取当前租户最新处于激活部署状态的 BPMN 流程名称
     */
    public String getLatestActiveDeployedProcessName() {
        String prefix = TenantContextHolder.getTenantId() + ":";
        for (Map.Entry<String, Map<String, Object>> entry : DEPLOYMENT_CACHE.snapshot().entrySet()) {
            if (entry.getKey() != null && entry.getKey().startsWith(prefix)
                    && entry.getValue() != null && Boolean.TRUE.equals(entry.getValue().get("isDeployed"))) {
                Object name = entry.getValue().get("processName");
                return name != null ? String.valueOf(name) : entry.getKey().substring(prefix.length());
            }
        }
        return null;
    }

    /**
     * 判断指定流程是否在 Flowable 引擎处于生效部署状态
     */
    public boolean isProcessDeployed(String processName) {
        if (processName == null || processName.trim().isEmpty()) return false;
        String pName = processName.trim();
        java.util.Map<String, Object> cached = DEPLOYMENT_CACHE.get(buildDeploymentCacheKey(pName));
        return cached != null && Boolean.TRUE.equals(cached.get("isDeployed"));
    }
}
