<template>
  <section
    class="wvg-root"
    aria-label="高性能双轴虚拟结果网格"
    @keydown.ctrl.c.prevent="handleKeyboardCopy"
    @keydown.meta.c.prevent="handleKeyboardCopy"
  >
    <!-- 顶部工具栏 -->
    <div class="wvg-toolbar">
      <div class="wvg-toolbar-left">
        <el-input
          v-model="filterQuery"
          size="small"
          clearable
          placeholder="检索当前结果集任意列..."
          :prefix-icon="Search"
          style="width: 210px;"
        />

        <el-button
          size="small"
          :type="showWhitespace ? 'primary' : 'default'"
          :plain="!showWhitespace"
          @click="showWhitespace = !showWhitespace"
        >
          空白/NULL显影
        </el-button>

        <el-button
          size="small"
          :type="showPivotPanel ? 'success' : 'default'"
          :plain="!showPivotPanel"
          @click="togglePivotPanel"
        >
          快捷透视 (Pivot)
        </el-button>

        <el-button
          size="small"
          :type="showTransposePanel ? 'primary' : 'default'"
          :plain="!showTransposePanel"
          title="行列转置对比与差异字段高亮"
          @click="toggleTransposePanel"
        >
          行列转置对比
        </el-button>

        <el-button
          v-if="enableRelatedRows"
          size="small"
          plain
          :disabled="!selectedSingleCell"
          title="根据选中单元格的值钻取外键父表/子表关联记录"
          @click="triggerSelectedCellDrillDown"
        >
          外键关联行
        </el-button>

        <el-button
          size="small"
          type="warning"
          plain
          :disabled="sortedRows.length === 0"
          title="将当前结果集钉住为比对基线快照"
          @click="handlePinCurrentResult"
        >
          钉住结果 (Pin)
        </el-button>

        <el-button
          v-if="pinnedLabel"
          size="small"
          type="success"
          plain
          :disabled="sortedRows.length === 0"
          @click="emit('open-pinned-diff')"
        >
          对比钉住快照 ({{ pinnedLabel }})
        </el-button>

        <el-button
          v-if="sortSpecs.length > 0"
          size="small"
          plain
          @click="sortSpecs = []"
        >
          清除排序 ({{ sortSpecs.length }})
        </el-button>

        <el-button
          v-if="pinnedLeftCols.length > 0 || pinnedRightCols.length > 0"
          size="small"
          plain
          @click="clearAllPins"
        >
          取消固定列 ({{ pinnedLeftCols.length + pinnedRightCols.length }})
        </el-button>

        <span class="wvg-meta-count">
          <b>{{ sortedRows.length }}</b> / {{ rows.length }} 行 · <b>{{ columns.length }}</b> 列
        </span>
      </div>

      <div class="wvg-toolbar-right">
        <el-tooltip
          :disabled="exportAllowed"
          content="当前数据库实例未开放数据导出或复制权限"
          placement="top"
        >
          <span>
            <el-dropdown
              trigger="click"
              :disabled="!exportAllowed || sortedRows.length === 0"
              @command="(cmd: string) => handleCopyFormat(cmd as GridCopyFormat)"
            >
              <el-button
                size="small"
                type="primary"
                plain
                :icon="CopyDocument"
                :disabled="!exportAllowed || sortedRows.length === 0"
              >
                {{ selectionSummaryLabel ? `复制选区 (${selectionSummaryLabel})` : '多格式复制' }}
                <el-icon class="el-icon--right"><ArrowDown /></el-icon>
              </el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item command="markdown">复制为 Markdown 表格</el-dropdown-item>
                  <el-dropdown-item command="csv">复制为 CSV</el-dropdown-item>
                  <el-dropdown-item command="json">复制为 JSON</el-dropdown-item>
                  <el-dropdown-item divided command="typescript">复制为 TypeScript 接口与数据</el-dropdown-item>
                  <el-dropdown-item command="java">复制为 Java Record 列表</el-dropdown-item>
                  <el-dropdown-item command="python">复制为 Python 字典列表</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </span>
        </el-tooltip>

        <el-tooltip
          :disabled="exportAllowed"
          content="当前数据库实例未开放数据导出或复制权限"
          placement="top"
        >
          <span>
            <el-dropdown
              trigger="click"
              :disabled="!exportAllowed || sortedRows.length === 0"
              @command="handleCustomExtractorCommand"
            >
              <el-button
                size="small"
                plain
                :disabled="!exportAllowed || sortedRows.length === 0"
              >
                12 种提取器
                <el-icon class="el-icon--right"><ArrowDown /></el-icon>
              </el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item
                    v-for="spec in CUSTOM_DATA_EXTRACTOR_SPECS"
                    :key="spec.format"
                    :command="spec.format"
                  >
                    {{ spec.label }}
                  </el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </span>
        </el-tooltip>

        <el-tooltip
          content="剪贴板复制的结果文本会自动嵌入不可见溯源盲水印，不影响常规排版与代码粘贴"
          placement="top"
        >
          <el-tag size="small" type="info" effect="plain" class="wvg-wm-tag">
            溯源水印保护
          </el-tag>
        </el-tooltip>

        <span class="wvg-sr-live" role="status" aria-live="polite">{{ statusAnnouncement }}</span>
      </div>
    </div>

    <!-- 快捷分组透视汇总面板 -->
    <div v-if="showPivotPanel && columns.length > 0" class="wvg-pivot-panel">
      <div class="wvg-pivot-controls">
        <span class="wvg-pivot-title">快捷分组透视 (Group-By)</span>
        <el-select v-model="pivotGroupCol" size="small" style="width: 170px;" placeholder="分组字段">
          <el-option v-for="col in columns" :key="`pg-${col}`" :label="col" :value="col" />
        </el-select>
        <el-select v-model="pivotAgg" size="small" style="width: 110px;">
          <el-option value="count" label="计数 COUNT" />
          <el-option value="sum" label="求和 SUM" />
          <el-option value="avg" label="均值 AVG" />
          <el-option value="min" label="最小 MIN" />
          <el-option value="max" label="最大 MAX" />
        </el-select>
        <el-select
          v-if="pivotAgg !== 'count'"
          v-model="pivotValueCol"
          size="small"
          style="width: 170px;"
          placeholder="指标数值列"
        >
          <el-option v-for="col in columns" :key="`pv-${col}`" :label="col" :value="col" />
        </el-select>
        <span class="wvg-pivot-meta">
          共 {{ pivotResult.groups.length }} 个分组 · 样本 {{ pivotResult.totalRows }} 行
        </span>
      </div>
      <div v-if="pivotResult.groups.length > 0" class="wvg-pivot-table-wrap">
        <table class="wvg-pivot-table">
          <thead>
            <tr>
              <th scope="col">{{ pivotResult.groupColumn }}</th>
              <th scope="col" style="width: 90px; text-align: right;">行数</th>
              <th v-if="pivotAgg !== 'count'" scope="col" style="width: 130px; text-align: right;">
                {{ pivotAgg.toUpperCase() }}({{ pivotResult.valueColumn || '-' }})
              </th>
              <th scope="col" style="width: 180px;">占比分布</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="grp in pivotResult.groups.slice(0, 30)" :key="`grp-${grp.groupKey}`">
              <td class="wvg-mono">{{ grp.groupKey }}</td>
              <td class="wvg-num">{{ grp.count }}</td>
              <td v-if="pivotAgg !== 'count'" class="wvg-num">
                {{ grp.value === null ? '—' : formatNumber(grp.value) }}
              </td>
              <td>
                <div class="wvg-bar-cell">
                  <div class="wvg-bar-track">
                    <div class="wvg-bar-fill" :style="{ width: `${Math.min(100, grp.sharePct)}%` }" />
                  </div>
                  <span class="wvg-bar-pct">{{ grp.sharePct.toFixed(1) }}%</span>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <!-- P10: 行列转置对比矩阵与 12 种数据提取器视图 -->
    <WebTransposedGridPanel
      v-if="showTransposePanel"
      :columns="columns"
      :rows="sortedRows"
      :table-name-hint="tableNameHint"
      :export-allowed="exportAllowed"
      :watermark-user="watermarkUser"
      :watermark-tenant="watermarkTenant"
      @close="showTransposePanel = false"
      @inspect-origin="handleInspectFromTranspose"
    />

    <!-- 双轴虚拟滚动视口 -->
    <div
      v-else
      ref="scrollViewportRef"
      class="wvg-viewport"
      :style="{ maxHeight: `${maxHeight}px` }"
      tabindex="0"
      role="region"
      aria-label="双轴虚拟滚动数据表格区域"
      @scroll.passive="handleScroll"
      @click="closeHeaderMenu"
    >
      <div v-if="columns.length === 0" class="wvg-empty">暂无结果列</div>
      <div v-else-if="sortedRows.length === 0" class="wvg-empty">当前筛选条件下无匹配数据</div>
      <table v-else class="wvg-table" :style="{ width: `${totalTableWidth}px` }">
        <thead>
          <tr>
            <!-- 固定行号列 -->
            <th
              scope="col"
              class="wvg-th wvg-idx-col wvg-sticky-left"
              :style="{ left: '0px', width: `${INDEX_COL_WIDTH}px`, minWidth: `${INDEX_COL_WIDTH}px`, zIndex: 6 }"
            >
              #
            </th>

            <!-- 左侧固定数据列 -->
            <th
              v-for="(item, pIdx) in leftPinnedColDescriptors"
              :key="`lh-${item.name}`"
              scope="col"
              class="wvg-th wvg-sticky-left"
              :class="{ 'wvg-pin-edge-left': pIdx === leftPinnedColDescriptors.length - 1 }"
              :aria-sort="getAriaSort(item.name)"
              :style="getLeftPinStyle(pIdx, item.width, true)"
              @contextmenu.prevent="openHeaderMenu($event, item.name, item.displayIndex)"
            >
              <div class="wvg-th-inner">
                <button
                  type="button"
                  class="wvg-sort-trigger"
                  aria-description="Sortable"
                  :title="getHeaderTitle(item.name)"
                  @click="handleHeaderSortClick($event, item.name)"
                >
                  <span class="wvg-col-label-wrap">
                    <span class="wvg-col-name">{{ item.name }}</span>
                    <span v-if="resolveMaskRule(item.name)" class="wvg-mask-chip">
                      {{ resolveMaskRule(item.name) }}
                    </span>
                    <svg
                      v-if="sparklineEnabled && columnSparklines[item.name]?.points"
                      :viewBox="`0 0 ${columnSparklines[item.name].width} ${columnSparklines[item.name].height}`"
                      width="48"
                      height="16"
                      class="wvg-header-spark"
                      aria-hidden="true"
                    >
                      <polyline :points="columnSparklines[item.name].points" fill="none" stroke="var(--c-accent)" stroke-width="1.5" />
                    </svg>
                  </span>
                  <span v-if="getSortBadge(item.name)" class="wvg-sort-badge" aria-hidden="true">
                    {{ getSortBadge(item.name) }}
                  </span>
                </button>
                <span
                  class="wvg-col-resizer"
                  title="拖拽调整列宽，双击自适应列宽"
                  @mousedown.stop.prevent="startColResize($event, item.name)"
                  @dblclick.stop.prevent="autoFitSingleColumn(item.name)"
                />
              </div>
            </th>

            <!-- 水平虚拟化左占位列 -->
            <th
              v-if="horizontalWindow.leftSpacerPx > 0"
              aria-hidden="true"
              class="wvg-th wvg-spacer-cell"
              :style="{ width: `${horizontalWindow.leftSpacerPx}px`, minWidth: `${horizontalWindow.leftSpacerPx}px` }"
            />

            <!-- 中间虚拟滚动可视列 -->
            <th
              v-for="item in visibleUnpinnedColDescriptors"
              :key="`mh-${item.name}`"
              scope="col"
              class="wvg-th"
              :aria-sort="getAriaSort(item.name)"
              :style="{ width: `${item.width}px`, minWidth: `${item.width}px`, maxWidth: `${item.width}px` }"
              @contextmenu.prevent="openHeaderMenu($event, item.name, item.displayIndex)"
            >
              <div class="wvg-th-inner">
                <button
                  type="button"
                  class="wvg-sort-trigger"
                  aria-description="Sortable"
                  :title="getHeaderTitle(item.name)"
                  @click="handleHeaderSortClick($event, item.name)"
                >
                  <span class="wvg-col-label-wrap">
                    <span class="wvg-col-name">{{ item.name }}</span>
                    <span v-if="resolveMaskRule(item.name)" class="wvg-mask-chip">
                      {{ resolveMaskRule(item.name) }}
                    </span>
                    <svg
                      v-if="sparklineEnabled && columnSparklines[item.name]?.points"
                      :viewBox="`0 0 ${columnSparklines[item.name].width} ${columnSparklines[item.name].height}`"
                      width="48"
                      height="16"
                      class="wvg-header-spark"
                      aria-hidden="true"
                    >
                      <polyline :points="columnSparklines[item.name].points" fill="none" stroke="var(--c-accent)" stroke-width="1.5" />
                    </svg>
                  </span>
                  <span v-if="getSortBadge(item.name)" class="wvg-sort-badge" aria-hidden="true">
                    {{ getSortBadge(item.name) }}
                  </span>
                </button>
                <span
                  class="wvg-col-resizer"
                  title="拖拽调整列宽，双击自适应列宽"
                  @mousedown.stop.prevent="startColResize($event, item.name)"
                  @dblclick.stop.prevent="autoFitSingleColumn(item.name)"
                />
              </div>
            </th>

            <!-- 水平虚拟化右占位列 -->
            <th
              v-if="horizontalWindow.rightSpacerPx > 0"
              aria-hidden="true"
              class="wvg-th wvg-spacer-cell"
              :style="{ width: `${horizontalWindow.rightSpacerPx}px`, minWidth: `${horizontalWindow.rightSpacerPx}px` }"
            />

            <!-- 右侧固定数据列 -->
            <th
              v-for="(item, pIdx) in rightPinnedColDescriptors"
              :key="`rh-${item.name}`"
              scope="col"
              class="wvg-th wvg-sticky-right"
              :class="{ 'wvg-pin-edge-right': pIdx === 0 }"
              :aria-sort="getAriaSort(item.name)"
              :style="getRightPinStyle(pIdx, item.width, true)"
              @contextmenu.prevent="openHeaderMenu($event, item.name, item.displayIndex)"
            >
              <div class="wvg-th-inner">
                <button
                  type="button"
                  class="wvg-sort-trigger"
                  aria-description="Sortable"
                  :title="getHeaderTitle(item.name)"
                  @click="handleHeaderSortClick($event, item.name)"
                >
                  <span class="wvg-col-label-wrap">
                    <span class="wvg-col-name">{{ item.name }}</span>
                    <span v-if="resolveMaskRule(item.name)" class="wvg-mask-chip">
                      {{ resolveMaskRule(item.name) }}
                    </span>
                    <svg
                      v-if="sparklineEnabled && columnSparklines[item.name]?.points"
                      :viewBox="`0 0 ${columnSparklines[item.name].width} ${columnSparklines[item.name].height}`"
                      width="48"
                      height="16"
                      class="wvg-header-spark"
                      aria-hidden="true"
                    >
                      <polyline :points="columnSparklines[item.name].points" fill="none" stroke="var(--c-accent)" stroke-width="1.5" />
                    </svg>
                  </span>
                  <span v-if="getSortBadge(item.name)" class="wvg-sort-badge" aria-hidden="true">
                    {{ getSortBadge(item.name) }}
                  </span>
                </button>
                <span
                  class="wvg-col-resizer"
                  title="拖拽调整列宽，双击自适应列宽"
                  @mousedown.stop.prevent="startColResize($event, item.name)"
                  @dblclick.stop.prevent="autoFitSingleColumn(item.name)"
                />
              </div>
            </th>
          </tr>
        </thead>

        <tbody>
          <!-- 垂直虚拟化顶部占位 -->
          <tr v-if="verticalWindow.topSpacerPx > 0" class="wvg-spacer-row" aria-hidden="true">
            <td :colspan="renderedColSpan" :style="{ height: `${verticalWindow.topSpacerPx}px`, padding: 0, border: 'none' }" />
          </tr>

          <!-- 可视行渲染 -->
          <tr
            v-for="rowEntry in visibleRowEntries"
            :key="`row-${rowEntry.viewIndex}`"
            class="wvg-tr"
            :class="{ 'is-striped': rowEntry.viewIndex % 2 === 1 }"
            :style="{ height: `${ROW_HEIGHT}px` }"
          >
            <!-- 行号 -->
            <td
              class="wvg-td wvg-idx-col wvg-sticky-left"
              :class="{ 'is-row-active': isRowInSelection(rowEntry.viewIndex) }"
              :style="{ left: '0px', width: `${INDEX_COL_WIDTH}px`, minWidth: `${INDEX_COL_WIDTH}px`, zIndex: 3 }"
              @mousedown.prevent="selectEntireRow(rowEntry.viewIndex, $event.shiftKey)"
            >
              {{ rowEntry.viewIndex + 1 }}
            </td>

            <!-- 左侧固定列单元格 -->
            <td
              v-for="(item, pIdx) in leftPinnedColDescriptors"
              :key="`lc-${rowEntry.viewIndex}-${item.name}`"
              class="wvg-td wvg-sticky-left"
              :class="getCellClassList(rowEntry.viewIndex, item.displayIndex, item.name, getCellRaw(rowEntry.row, item), pIdx === leftPinnedColDescriptors.length - 1 ? 'left-edge' : '')"
              :style="getLeftPinCellStyle(pIdx, item.width, item.name, getCellRaw(rowEntry.row, item))"
              @mousedown.left="handleCellMouseDown($event, rowEntry.viewIndex, item.displayIndex)"
              @mouseenter="handleCellMouseEnter(rowEntry.viewIndex, item.displayIndex)"
              @contextmenu.prevent="openCellMenu($event, rowEntry.viewIndex, item.name, getCellRaw(rowEntry.row, item), rowEntry.row)"
              @dblclick="openCellInspector(rowEntry.viewIndex, item.name, getCellRaw(rowEntry.row, item), rowEntry.row)"
            >
              <div class="wvg-cell-content">
                <span
                  v-if="dataBarEnabled && getCellDataBarWidth(item.name, getCellRaw(rowEntry.row, item)) !== null"
                  class="wvg-cell-databar"
                  :style="{ width: `${getCellDataBarWidth(item.name, getCellRaw(rowEntry.row, item))}%` }"
                  aria-hidden="true"
                />
                <span v-if="isCellNull(getCellRaw(rowEntry.row, item))" class="wvg-null-badge">&lt;NULL&gt;</span>
                <span v-else-if="showWhitespace && isEmptyStr(getCellRaw(rowEntry.row, item))" class="wvg-empty-str-badge">""</span>
                <span v-else class="wvg-cell-text">{{ renderCellText(getCellRaw(rowEntry.row, item)) }}</span>
                <span
                  v-if="showWhitespace && hasCellWsAnomaly(getCellRaw(rowEntry.row, item))"
                  class="wvg-ws-dot"
                  title="包含首尾空格、制表符、换行或零宽字符"
                />
                <button
                  type="button"
                  class="wvg-inspect-btn"
                  title="预览详情 / JSON 树 / 空间矢量"
                  @mousedown.stop
                  @click.stop="openCellInspector(rowEntry.viewIndex, item.name, getCellRaw(rowEntry.row, item), rowEntry.row)"
                >
                  ⤢
                </button>
              </div>
            </td>

            <!-- 水平左占位 -->
            <td
              v-if="horizontalWindow.leftSpacerPx > 0"
              aria-hidden="true"
              class="wvg-td wvg-spacer-cell"
              :style="{ width: `${horizontalWindow.leftSpacerPx}px`, minWidth: `${horizontalWindow.leftSpacerPx}px` }"
            />

            <!-- 中间可视数据列单元格 -->
            <td
              v-for="item in visibleUnpinnedColDescriptors"
              :key="`mc-${rowEntry.viewIndex}-${item.name}`"
              class="wvg-td"
              :class="getCellClassList(rowEntry.viewIndex, item.displayIndex, item.name, getCellRaw(rowEntry.row, item), '')"
              :style="getMiddleCellStyle(item.width, item.name, getCellRaw(rowEntry.row, item))"
              @mousedown.left="handleCellMouseDown($event, rowEntry.viewIndex, item.displayIndex)"
              @mouseenter="handleCellMouseEnter(rowEntry.viewIndex, item.displayIndex)"
              @contextmenu.prevent="openCellMenu($event, rowEntry.viewIndex, item.name, getCellRaw(rowEntry.row, item), rowEntry.row)"
              @dblclick="openCellInspector(rowEntry.viewIndex, item.name, getCellRaw(rowEntry.row, item), rowEntry.row)"
            >
              <div class="wvg-cell-content">
                <span
                  v-if="dataBarEnabled && getCellDataBarWidth(item.name, getCellRaw(rowEntry.row, item)) !== null"
                  class="wvg-cell-databar"
                  :style="{ width: `${getCellDataBarWidth(item.name, getCellRaw(rowEntry.row, item))}%` }"
                  aria-hidden="true"
                />
                <span v-if="isCellNull(getCellRaw(rowEntry.row, item))" class="wvg-null-badge">&lt;NULL&gt;</span>
                <span v-else-if="showWhitespace && isEmptyStr(getCellRaw(rowEntry.row, item))" class="wvg-empty-str-badge">""</span>
                <span v-else class="wvg-cell-text">{{ renderCellText(getCellRaw(rowEntry.row, item)) }}</span>
                <span
                  v-if="showWhitespace && hasCellWsAnomaly(getCellRaw(rowEntry.row, item))"
                  class="wvg-ws-dot"
                  title="包含首尾空格、制表符、换行或零宽字符"
                />
                <button
                  type="button"
                  class="wvg-inspect-btn"
                  title="预览详情 / JSON 树 / 空间矢量"
                  @mousedown.stop
                  @click.stop="openCellInspector(rowEntry.viewIndex, item.name, getCellRaw(rowEntry.row, item), rowEntry.row)"
                >
                  ⤢
                </button>
              </div>
            </td>

            <!-- 水平右占位 -->
            <td
              v-if="horizontalWindow.rightSpacerPx > 0"
              aria-hidden="true"
              class="wvg-td wvg-spacer-cell"
              :style="{ width: `${horizontalWindow.rightSpacerPx}px`, minWidth: `${horizontalWindow.rightSpacerPx}px` }"
            />

            <!-- 右侧固定列单元格 -->
            <td
              v-for="(item, pIdx) in rightPinnedColDescriptors"
              :key="`rc-${rowEntry.viewIndex}-${item.name}`"
              class="wvg-td wvg-sticky-right"
              :class="getCellClassList(rowEntry.viewIndex, item.displayIndex, item.name, getCellRaw(rowEntry.row, item), pIdx === 0 ? 'right-edge' : '')"
              :style="getRightPinCellStyle(pIdx, item.width, item.name, getCellRaw(rowEntry.row, item))"
              @mousedown.left="handleCellMouseDown($event, rowEntry.viewIndex, item.displayIndex)"
              @mouseenter="handleCellMouseEnter(rowEntry.viewIndex, item.displayIndex)"
              @contextmenu.prevent="openCellMenu($event, rowEntry.viewIndex, item.name, getCellRaw(rowEntry.row, item), rowEntry.row)"
              @dblclick="openCellInspector(rowEntry.viewIndex, item.name, getCellRaw(rowEntry.row, item), rowEntry.row)"
            >
              <div class="wvg-cell-content">
                <span
                  v-if="dataBarEnabled && getCellDataBarWidth(item.name, getCellRaw(rowEntry.row, item)) !== null"
                  class="wvg-cell-databar"
                  :style="{ width: `${getCellDataBarWidth(item.name, getCellRaw(rowEntry.row, item))}%` }"
                  aria-hidden="true"
                />
                <span v-if="isCellNull(getCellRaw(rowEntry.row, item))" class="wvg-null-badge">&lt;NULL&gt;</span>
                <span v-else-if="showWhitespace && isEmptyStr(getCellRaw(rowEntry.row, item))" class="wvg-empty-str-badge">""</span>
                <span v-else class="wvg-cell-text">{{ renderCellText(getCellRaw(rowEntry.row, item)) }}</span>
                <span
                  v-if="showWhitespace && hasCellWsAnomaly(getCellRaw(rowEntry.row, item))"
                  class="wvg-ws-dot"
                  title="包含首尾空格、制表符、换行或零宽字符"
                />
                <button
                  type="button"
                  class="wvg-inspect-btn"
                  title="预览详情 / JSON 树 / 空间矢量"
                  @mousedown.stop
                  @click.stop="openCellInspector(rowEntry.viewIndex, item.name, getCellRaw(rowEntry.row, item), rowEntry.row)"
                >
                  ⤢
                </button>
              </div>
            </td>
          </tr>

          <!-- 垂直虚拟化底部占位 -->
          <tr v-if="verticalWindow.bottomSpacerPx > 0" class="wvg-spacer-row" aria-hidden="true">
            <td :colspan="renderedColSpan" :style="{ height: `${verticalWindow.bottomSpacerPx}px`, padding: 0, border: 'none' }" />
          </tr>
        </tbody>
      </table>
    </div>

    <!-- 底部即时选区统计条 (Excel Status Bar) -->
    <div class="wvg-stats-bar">
      <div class="wvg-stats-left">
        <span class="wvg-hint-tip">提示：拖拽或 Shift+点击框选统计 · Shift+点击表头多列排序 · 右键表头固定列/复制列名 · 双击列边框自适应宽</span>
      </div>
      <div v-if="selectionStats.count > 0" class="wvg-stats-metrics">
        <span class="wvg-metric-chip">选区 <b>{{ selectionSummaryLabel }}</b></span>
        <span class="wvg-metric-chip">单元格 <b>{{ selectionStats.count }}</b></span>
        <span class="wvg-metric-chip">非空 <b>{{ selectionStats.nonNull }}</b></span>
        <span class="wvg-metric-chip">去重 <b>{{ selectionStats.distinct }}</b></span>
        <template v-if="selectionStats.numericCount > 0">
          <span class="wvg-metric-chip is-accent">求和 <b>{{ formatNumber(selectionStats.sum!) }}</b></span>
          <span class="wvg-metric-chip is-accent">均值 <b>{{ formatNumber(selectionStats.avg!) }}</b></span>
          <span class="wvg-metric-chip">中位数 <b>{{ formatNumber(selectionStats.median!) }}</b></span>
          <span class="wvg-metric-chip">最小 <b>{{ formatNumber(selectionStats.min!) }}</b></span>
          <span class="wvg-metric-chip">最大 <b>{{ formatNumber(selectionStats.max!) }}</b></span>
        </template>
      </div>
    </div>

    <!-- 列头右键菜单 -->
    <div
      v-if="headerMenu.visible"
      class="wvg-context-menu"
      :style="{ left: `${headerMenu.x}px`, top: `${headerMenu.y}px` }"
      @click.stop
    >
      <div class="wvg-menu-header">{{ headerMenu.column }}</div>
      <button type="button" class="wvg-menu-item" @click="copyHeaderColumnNames('plain')">
        复制列名（纯文本）
      </button>
      <button type="button" class="wvg-menu-item" @click="copyHeaderColumnNames('comma')">
        复制列名（逗号分隔）
      </button>
      <button type="button" class="wvg-menu-item" @click="copyHeaderColumnNames('quoted')">
        复制列名（反引号包裹）
      </button>
      <div class="wvg-menu-sep" />
      <button type="button" class="wvg-menu-item" @click="pinColumn(headerMenu.column, 'left')">
        固定该列到左侧
      </button>
      <button type="button" class="wvg-menu-item" @click="pinColumn(headerMenu.column, 'right')">
        固定该列到右侧
      </button>
      <button
        v-if="isColumnPinned(headerMenu.column)"
        type="button"
        class="wvg-menu-item"
        @click="unpinColumn(headerMenu.column)"
      >
        取消固定该列
      </button>
      <div class="wvg-menu-sep" />
      <button type="button" class="wvg-menu-item" @click="autoFitSingleColumn(headerMenu.column); closeHeaderMenu()">
        自适应当前列宽
      </button>
      <button type="button" class="wvg-menu-item" @click="autoFitAllColumns(); closeHeaderMenu()">
        自适应全部列宽
      </button>
      <button
        v-if="sortSpecs.length > 0"
        type="button"
        class="wvg-menu-item"
        @click="clearSortAndCloseMenu"
      >
        清除所有列排序
      </button>
    </div>

    <!-- 单元格右键菜单（外键关联行钻取 / 大字段嗅探 / 钉住结果） -->
    <div
      v-if="cellMenu.visible"
      class="wvg-context-menu"
      :style="{ left: `${cellMenu.x}px`, top: `${cellMenu.y}px` }"
      @click.stop
    >
      <div class="wvg-menu-header">{{ cellMenu.column }} (行 #{{ cellMenu.rowIndex + 1 }})</div>
      <button
        v-if="enableRelatedRows"
        type="button"
        class="wvg-menu-item"
        @click="handleCellMenuDrillRelated"
      >
        外键关联行钻取（父/子表联动）
      </button>
      <button type="button" class="wvg-menu-item" @click="handleCellMenuInspect">
        大字段 / 二进制嗅探预览
      </button>
      <button type="button" class="wvg-menu-item" @click="handleCellMenuJsonTree">
        JSON 树形浏览与精准更新 SQL
      </button>
      <button type="button" class="wvg-menu-item" :disabled="!exportAllowed" @click="handleCellMenuCopy">
        复制单元格值
      </button>
      <div class="wvg-menu-sep" />
      <button type="button" class="wvg-menu-item" @click="handleCellMenuPinResult">
        钉住当前结果集作为比对基线
      </button>
    </div>

    <!-- 单元格 JSON / 二进制嗅探解码 & 离线 WKT/GeoJSON 空间矢量预览抽屉 -->
    <el-drawer
      v-model="inspectorVisible"
      title="单元格内容、大字段二进制解码与空间矢量预览"
      size="min(580px, 92vw)"
      append-to-body
      destroy-on-close
    >
      <div v-if="inspectedCell" class="wvg-inspector">
        <div class="wvg-inspector-meta">
          <div class="wvg-meta-pair">
            <span class="wvg-meta-k">字段名</span>
            <code class="wvg-meta-v">{{ inspectedCell.column }}</code>
          </div>
          <div class="wvg-meta-pair">
            <span class="wvg-meta-k">行号</span>
            <code class="wvg-meta-v">#{{ inspectedCell.rowNo }}</code>
          </div>
          <div class="wvg-meta-pair">
            <span class="wvg-meta-k">类型 / 长度</span>
            <el-tag size="small" :type="inspectedCell.geoPreview ? 'warning' : (inspectedCell.isJson ? 'success' : 'info')">
              {{ inspectedCell.geoPreview ? `${inspectedCell.geoPreview.kind} · ${inspectedCell.geoPreview.geometryType}` : inspectedCell.valueType }}
            </el-tag>
            <span class="wvg-meta-len">{{ inspectedCell.charLength }} 字符</span>
          </div>
        </div>

        <!-- 空白字符诊断提示 -->
        <div v-if="inspectedCell.wsInfo.hasAnomaly || inspectedCell.wsInfo.isEmptyString" class="wvg-ws-diag-strip">
          <el-tag v-if="inspectedCell.wsInfo.isEmptyString" size="small" type="warning">空字符串 ("")</el-tag>
          <el-tag v-if="inspectedCell.wsInfo.leadingSpaces > 0" size="small" type="warning">
            前导空格 × {{ inspectedCell.wsInfo.leadingSpaces }}
          </el-tag>
          <el-tag v-if="inspectedCell.wsInfo.trailingSpaces > 0" size="small" type="danger">
            尾随空格 × {{ inspectedCell.wsInfo.trailingSpaces }}
          </el-tag>
          <el-tag v-if="inspectedCell.wsInfo.hasTab" size="small" type="info">包含制表符 (TAB)</el-tag>
          <el-tag v-if="inspectedCell.wsInfo.hasNewline" size="small" type="info">包含多行换行符</el-tag>
          <el-tag v-if="inspectedCell.wsInfo.hasZeroWidth" size="small" type="danger">包含不可见零宽字符</el-tag>
        </div>

        <!-- 大字段自动嗅探解码卡片（Base64 / JWT / Gzip / Zlib / MessagePack / Protobuf / 媒体魔数） -->
        <div v-if="inspectedBinary?.detected" class="wvg-bin-card">
          <div class="wvg-bin-head">
            <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap;">
              <el-tag size="small" type="primary" effect="dark">{{ inspectedBinary.badgeLabel }}</el-tag>
              <span class="wvg-bin-sum">{{ inspectedBinary.summary }}</span>
            </div>
            <el-button
              v-if="inspectedBinary.decodedText"
              size="small"
              link
              type="primary"
              :disabled="!exportAllowed"
              @click="copyDecodedBinaryText"
            >
              复制解码结果
            </el-button>
          </div>

          <!-- JWT Claims & 过期状态 -->
          <div v-if="inspectedBinary.jwt" class="wvg-bin-body">
            <div class="wvg-jwt-badges">
              <el-tag
                size="small"
                :type="inspectedBinary.jwt.status === 'VALID' ? 'success' : (inspectedBinary.jwt.status === 'EXPIRED' ? 'danger' : 'warning')"
                effect="dark"
              >
                {{ inspectedBinary.jwt.statusMessage }}
              </el-tag>
              <el-tag size="small" type="info" effect="plain">算法: {{ inspectedBinary.jwt.algorithm }}</el-tag>
              <el-tag v-if="inspectedBinary.jwt.subject" size="small" effect="plain">sub: {{ inspectedBinary.jwt.subject }}</el-tag>
              <el-tag v-if="inspectedBinary.jwt.expiresAtIso" size="small" effect="plain">exp: {{ inspectedBinary.jwt.expiresAtIso }}</el-tag>
            </div>
            <pre class="wvg-bin-pre">{{ inspectedBinary.decodedText }}</pre>
          </div>

          <!-- Gzip / Zlib 压缩流在线解压预览 -->
          <div v-else-if="inspectedBinary.compression" class="wvg-bin-body">
            <div class="wvg-bin-note">{{ inspectedBinary.compression.note }}</div>
            <pre v-if="inspectedBinary.decodedText" class="wvg-bin-pre">{{ inspectedBinary.decodedText }}</pre>
          </div>

          <!-- Protobuf 线格式解码表 + 自定义字段名映射 -->
          <div v-else-if="inspectedBinary.protobufFields" class="wvg-bin-body">
            <div class="wvg-proto-map-row">
              <el-input
                v-model="protoFieldMapInput"
                size="small"
                placeholder="自定义 Proto 字段映射（如：1=user_id, 2=email），实时重命名字段"
                clearable
                @input="redecodeCurrentProtobuf"
              />
            </div>
            <el-table :data="inspectedBinary.protobufFields" size="small" border stripe max-height="210" style="margin-bottom: 8px;">
              <el-table-column prop="fieldNumber" label="Tag #" width="66" align="center" />
              <el-table-column prop="fieldName" label="字段名" width="125" />
              <el-table-column prop="wireTypeLabel" label="线格式" width="120" />
              <el-table-column prop="value" label="解码值" min-width="150" show-overflow-tooltip />
            </el-table>
            <pre v-if="inspectedBinary.decodedText" class="wvg-bin-pre">{{ inspectedBinary.decodedText }}</pre>
          </div>

          <!-- 图片魔数预览 -->
          <div v-else-if="inspectedBinary.mediaDataUrl" class="wvg-bin-body">
            <img :src="inspectedBinary.mediaDataUrl" alt="二进制图片预览" class="wvg-bin-img" />
          </div>

          <!-- MessagePack / Base64 / Hex 解码文本 -->
          <div v-else-if="inspectedBinary.decodedText" class="wvg-bin-body">
            <pre class="wvg-bin-pre">{{ inspectedBinary.decodedText }}</pre>
          </div>

          <div v-if="inspectedBinary.hexPreview" class="wvg-bin-hex">
            Hex ({{ inspectedBinary.byteLength }} B): <code>{{ inspectedBinary.hexPreview }}</code>
          </div>
        </div>

        <!-- 离线 WKT / GeoJSON 矢量 SVG 预览卡片 -->
        <div v-if="inspectedCell.geoPreview" class="wvg-geo-card">
          <div class="wvg-geo-card-head">
            <span>离线空间矢量预览 ({{ inspectedCell.geoPreview.kind }} · {{ inspectedCell.geoPreview.geometryType }})</span>
            <span class="wvg-geo-stat">顶点数：{{ inspectedCell.geoPreview.vertexCount }}</span>
          </div>
          <svg
            class="wvg-geo-svg"
            :viewBox="inspectedCell.geoPreview.viewBox"
            role="img"
            aria-label="空间几何图形离线矢量预览"
          >
            <rect x="0" y="0" :width="inspectedCell.geoPreview.width" :height="inspectedCell.geoPreview.height" class="wvg-geo-bg" />
            <path
              v-for="(d, idx) in inspectedCell.geoPreview.paths"
              :key="`gp-${idx}`"
              :d="d"
              class="wvg-geo-path"
            />
            <circle
              v-for="(pt, idx) in inspectedCell.geoPreview.points"
              :key="`gpt-${idx}`"
              :cx="pt.cx"
              :cy="pt.cy"
              r="4.5"
              class="wvg-geo-point"
            />
          </svg>
          <div class="wvg-geo-bbox">
            范围 X: [{{ formatNumber(inspectedCell.geoPreview.bbox.minX) }}, {{ formatNumber(inspectedCell.geoPreview.bbox.maxX) }}]
            · Y: [{{ formatNumber(inspectedCell.geoPreview.bbox.minY) }}, {{ formatNumber(inspectedCell.geoPreview.bbox.maxY) }}]
          </div>
        </div>

        <div class="wvg-inspector-actions">
          <el-radio-group v-if="inspectedCell.isJson" v-model="inspectorViewMode" size="small">
            <el-radio-button value="pretty">JSON 格式化</el-radio-button>
            <el-radio-button value="raw">原始文本</el-radio-button>
          </el-radio-group>
          <el-button
            v-if="inspectedCell.isJson"
            size="small"
            type="success"
            plain
            @click="openJsonTreeFromInspector"
          >
            JSON 树与精准局部更新 SQL
          </el-button>
          <el-button
            size="small"
            type="primary"
            plain
            :icon="CopyDocument"
            :disabled="!exportAllowed"
            @click="copyInspectedCell"
          >
            复制单元格内容
          </el-button>
        </div>

        <div v-if="inspectedCell.isNull" class="wvg-inspector-null">
          该字段值为数据库 <code>NULL</code>
        </div>
        <pre v-else class="wvg-inspector-pre">{{
          inspectedCell.isJson && inspectorViewMode === 'pretty'
            ? inspectedCell.prettyText
            : inspectedCell.rawText
        }}</pre>
      </div>
    </el-drawer>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { ArrowDown, CopyDocument, Search } from '@element-plus/icons-vue'
import { embedBlindWatermark } from '../../utils/blindWatermark'
import WebTransposedGridPanel from './WebTransposedGridPanel.vue'
import {
  CUSTOM_DATA_EXTRACTOR_SPECS,
  buildInlineSparklineSvgPoints,
  computeCellDataBarPct,
  computeColumnHeatmapStyle,
  computeColumnNumericRange,
  extractDataWithFormat,
  type ColumnNumericRange,
  type CustomDataExtractorFormat,
  type SparklineSvgResult
} from '../../utils/zenithWorkbenchTools'
import {
  inspectBinaryPayload,
  parseCustomProtoFieldMap,
  type BinaryPayloadInspection
} from '../../utils/binaryPayloadDecoder'
import {
  computeHorizontalColumnWindow,
  computeQuickPivot,
  computeRangeStats,
  computeVerticalWindow,
  estimateAutoFitColumnWidth,
  extractGeoSvgPreview,
  formatColumnNamesCopy,
  formatGridRowsAs,
  getGridCellValue,
  inspectCellWhitespace,
  isCellInSelection,
  isNullCell,
  normalizeSelectionBounds,
  sortGridRows,
  stringifyGridCell,
  toggleMultiColumnSort,
  type CellWhitespaceInfo,
  type GeoSvgPreview,
  type GridCopyFormat,
  type GridRow,
  type GridSelectionRange,
  type GridSortSpec,
  type PivotAggregation
} from '../../utils/webGridTools'

interface ColumnMetaBrief {
  columnName?: string
  columnType?: string
  dataType?: string
  columnComment?: string
  columnKey?: string
}

interface OrderedColumnDescriptor {
  name: string
  origIndex: number
  displayIndex: number
  width: number
}

const ROW_HEIGHT = 32
const INDEX_COL_WIDTH = 54
const DEFAULT_COL_WIDTH = 164

const props = withDefaults(
  defineProps<{
    columns: string[]
    rows: GridRow[]
    columnMetaMap?: Record<string, ColumnMetaBrief>
    maskedColumns?: Record<string, string>
    getMaskRule?: (col: string) => string
    exportAllowed?: boolean
    watermarkUser?: string
    watermarkTenant?: string
    tableNameHint?: string
    treatStringNull?: boolean
    maxHeight?: number
    pinnedLabel?: string
    enableRelatedRows?: boolean
    heatmapEnabled?: boolean
    dataBarEnabled?: boolean
    sparklineEnabled?: boolean
  }>(),
  {
    columnMetaMap: () => ({}),
    maskedColumns: () => ({}),
    exportAllowed: true,
    watermarkUser: '',
    watermarkTenant: '1',
    tableNameHint: 'QueryResult',
    treatStringNull: true,
    maxHeight: 420,
    pinnedLabel: '',
    enableRelatedRows: true,
    heatmapEnabled: false,
    dataBarEnabled: false,
    sparklineEnabled: false
  }
)

const emit = defineEmits<{
  (e: 'drill-related-rows', payload: { column: string; value: unknown; row: GridRow; rowIndex: number }): void
  (e: 'pin-result', payload: { columns: string[]; rows: GridRow[] }): void
  (e: 'open-pinned-diff'): void
  (e: 'open-json-tree', payload: { column: string; rawValue: unknown; rowData: Record<string, unknown> | null }): void
}>()

const scrollViewportRef = ref<HTMLElement | null>(null)
const scrollTop = ref(0)
const scrollLeft = ref(0)
const viewportHeight = ref(props.maxHeight)
const viewportWidth = ref(960)
const filterQuery = ref('')
const showWhitespace = ref(false)
const showPivotPanel = ref(false)
const showTransposePanel = ref(false)
const inspectedRowData = ref<Record<string, unknown> | null>(null)
const pivotGroupCol = ref('')
const pivotValueCol = ref('')
const pivotAgg = ref<PivotAggregation>('count')

const sortSpecs = ref<GridSortSpec[]>([])
const pinnedLeftCols = ref<string[]>([])
const pinnedRightCols = ref<string[]>([])
const columnWidths = reactive<Record<string, number>>({})

const selectionRange = ref<GridSelectionRange | null>(null)
const isDraggingSelection = ref(false)
const statusAnnouncement = ref('')
let rafId: number | null = null
let announcementTimer: ReturnType<typeof setTimeout> | null = null

const headerMenu = reactive({
  visible: false,
  x: 0,
  y: 0,
  column: '',
  displayIndex: 0
})

const cellMenu = reactive<{
  visible: boolean
  x: number
  y: number
  rowIndex: number
  column: string
  rawValue: unknown
  row: GridRow | null
}>({
  visible: false,
  x: 0,
  y: 0,
  rowIndex: 0,
  column: '',
  rawValue: null,
  row: null
})

const inspectorVisible = ref(false)
const inspectorViewMode = ref<'pretty' | 'raw'>('pretty')
const protoFieldMapInput = ref('')
const inspectedBinary = ref<BinaryPayloadInspection | null>(null)
const inspectedRawValue = ref<unknown>(null)
const inspectedCell = ref<{
  rowNo: number
  column: string
  isNull: boolean
  isJson: boolean
  valueType: string
  charLength: number
  rawText: string
  prettyText: string
  wsInfo: CellWhitespaceInfo
  geoPreview: GeoSvgPreview | null
} | null>(null)

const nullOpts = computed(() => ({ treatStringNull: props.treatStringNull }))

const getColWidth = (col: string): number => columnWidths[col] ?? DEFAULT_COL_WIDTH

const filteredRows = computed<GridRow[]>(() => {
  const kw = filterQuery.value.trim().toLowerCase()
  if (!kw) return props.rows
  const out: GridRow[] = []
  for (let i = 0; i < props.rows.length; i += 1) {
    const r = props.rows[i]
    for (let c = 0; c < props.columns.length; c += 1) {
      const val = getGridCellValue(r, props.columns[c], c)
      if (!isNullCell(val, nullOpts.value) && stringifyGridCell(val).toLowerCase().includes(kw)) {
        out.push(r)
        break
      }
    }
  }
  return out
})

const sortedRows = computed<GridRow[]>(() =>
  sortGridRows(filteredRows.value, props.columns, sortSpecs.value, nullOpts.value)
)

// 将列按 左固定 -> 普通滚动列 -> 右固定 组织
const orderedColumns = computed<OrderedColumnDescriptor[]>(() => {
  const origIdxMap = new Map<string, number>()
  props.columns.forEach((c, idx) => origIdxMap.set(c, idx))

  const leftValid = pinnedLeftCols.value.filter((c) => origIdxMap.has(c))
  const leftSet = new Set(leftValid)
  const rightValid = pinnedRightCols.value.filter((c) => origIdxMap.has(c) && !leftSet.has(c))
  const rightSet = new Set(rightValid)
  const middle = props.columns.filter((c) => !leftSet.has(c) && !rightSet.has(c))

  const merged = [...leftValid, ...middle, ...rightValid]
  return merged.map((name, displayIndex) => ({
    name,
    origIndex: origIdxMap.get(name) ?? 0,
    displayIndex,
    width: getColWidth(name)
  }))
})

const leftPinnedColDescriptors = computed(() =>
  orderedColumns.value.slice(0, pinnedLeftCols.value.filter((c) => props.columns.includes(c)).length)
)

const rightPinnedCount = computed(() => {
  const leftSet = new Set(leftPinnedColDescriptors.value.map((d) => d.name))
  return pinnedRightCols.value.filter((c) => props.columns.includes(c) && !leftSet.has(c)).length
})

const unpinnedColDescriptors = computed(() =>
  orderedColumns.value.slice(
    leftPinnedColDescriptors.value.length,
    orderedColumns.value.length - rightPinnedCount.value
  )
)

const rightPinnedColDescriptors = computed(() =>
  rightPinnedCount.value > 0
    ? orderedColumns.value.slice(orderedColumns.value.length - rightPinnedCount.value)
    : []
)

const unpinnedColWidths = computed(() => unpinnedColDescriptors.value.map((d) => d.width))

const leftPinnedTotalWidth = computed(() =>
  leftPinnedColDescriptors.value.reduce((acc, d) => acc + d.width, 0)
)
const rightPinnedTotalWidth = computed(() =>
  rightPinnedColDescriptors.value.reduce((acc, d) => acc + d.width, 0)
)

const horizontalWindow = computed(() => {
  const effectiveViewport = Math.max(
    180,
    viewportWidth.value - INDEX_COL_WIDTH - leftPinnedTotalWidth.value - rightPinnedTotalWidth.value
  )
  return computeHorizontalColumnWindow(
    unpinnedColWidths.value,
    scrollLeft.value,
    effectiveViewport,
    240
  )
})

const visibleUnpinnedColDescriptors = computed(() =>
  unpinnedColDescriptors.value.slice(horizontalWindow.value.startIndex, horizontalWindow.value.endIndex)
)

const totalTableWidth = computed(
  () =>
    INDEX_COL_WIDTH +
    leftPinnedTotalWidth.value +
    horizontalWindow.value.totalWidthPx +
    rightPinnedTotalWidth.value
)

const renderedColSpan = computed(
  () =>
    1 +
    leftPinnedColDescriptors.value.length +
    (horizontalWindow.value.leftSpacerPx > 0 ? 1 : 0) +
    visibleUnpinnedColDescriptors.value.length +
    (horizontalWindow.value.rightSpacerPx > 0 ? 1 : 0) +
    rightPinnedColDescriptors.value.length
)

const verticalWindow = computed(() =>
  computeVerticalWindow(
    sortedRows.value.length,
    ROW_HEIGHT,
    scrollTop.value,
    viewportHeight.value || props.maxHeight,
    8
  )
)

const visibleRowEntries = computed(() => {
  const out: Array<{ viewIndex: number; row: GridRow }> = []
  for (let i = verticalWindow.value.startIndex; i < verticalWindow.value.endIndex; i += 1) {
    out.push({ viewIndex: i, row: sortedRows.value[i] })
  }
  return out
})

// 矩形选区统计（基于 orderedColumns 显示列顺序）
const normalizedSelection = computed(() =>
  normalizeSelectionBounds(selectionRange.value, sortedRows.value.length, orderedColumns.value.length)
)

const orderedColNames = computed(() => orderedColumns.value.map((d) => d.name))

const selectionStats = computed(() => {
  if (!normalizedSelection.value) {
    return computeRangeStats([], [], null, nullOpts.value)
  }
  // 将有序显示列映射到统一值读取（按对象键名或原始列下标）
  const b = normalizedSelection.value
  const projectedRows: unknown[][] = []
  for (let r = b.minRow; r <= b.maxRow; r += 1) {
    const row = sortedRows.value[r]
    const vals: unknown[] = []
    for (let c = b.minCol; c <= b.maxCol; c += 1) {
      const desc = orderedColumns.value[c]
      vals.push(getGridCellValue(row, desc.name, desc.origIndex))
    }
    projectedRows.push(vals)
  }
  const sliceCols = orderedColNames.value.slice(b.minCol, b.maxCol + 1)
  return computeRangeStats(
    projectedRows,
    sliceCols,
    { minRow: 0, maxRow: projectedRows.length - 1, minCol: 0, maxCol: sliceCols.length - 1 },
    nullOpts.value
  )
})

const selectionSummaryLabel = computed(() => {
  const b = normalizedSelection.value
  if (!b) return ''
  const rSpan = b.maxRow - b.minRow + 1
  const cSpan = b.maxCol - b.minCol + 1
  return `${rSpan}行×${cSpan}列`
})

const selectedSingleCell = computed(() => {
  const b = normalizedSelection.value
  if (!b) return null
  const desc = orderedColumns.value[b.minCol]
  const row = sortedRows.value[b.minRow]
  if (!desc || !row) return null
  return {
    rowIndex: b.minRow,
    column: desc.name,
    value: getGridCellValue(row, desc.name, desc.origIndex),
    row
  }
})

const triggerSelectedCellDrillDown = () => {
  const sel = selectedSingleCell.value
  if (!sel) return
  emit('drill-related-rows', sel)
}

const handlePinCurrentResult = () => {
  if (props.columns.length === 0 || sortedRows.value.length === 0) return
  emit('pin-result', {
    columns: [...props.columns],
    rows: sortedRows.value.slice(0, 1000)
  })
}

const pivotResult = computed(() =>
  computeQuickPivot(
    sortedRows.value,
    props.columns,
    pivotGroupCol.value || props.columns[0] || '',
    pivotAgg.value === 'count' ? null : pivotValueCol.value || props.columns[0] || null,
    pivotAgg.value,
    100,
    nullOpts.value
  )
)

const getLeftPinStyle = (pIdx: number, width: number, isHeader: boolean): Record<string, string | number> => {
  let left = INDEX_COL_WIDTH
  for (let i = 0; i < pIdx; i += 1) {
    left += leftPinnedColDescriptors.value[i].width
  }
  return {
    left: `${left}px`,
    width: `${width}px`,
    minWidth: `${width}px`,
    maxWidth: `${width}px`,
    zIndex: isHeader ? 5 : 2
  }
}

const getRightPinStyle = (pIdx: number, width: number, isHeader: boolean): Record<string, string | number> => {
  let right = 0
  for (let i = pIdx + 1; i < rightPinnedColDescriptors.value.length; i += 1) {
    right += rightPinnedColDescriptors.value[i].width
  }
  return {
    right: `${right}px`,
    width: `${width}px`,
    minWidth: `${width}px`,
    maxWidth: `${width}px`,
    zIndex: isHeader ? 5 : 2
  }
}

const columnNumericRanges = computed<Record<string, ColumnNumericRange>>(() => {
  const out: Record<string, ColumnNumericRange> = {}
  if (!props.heatmapEnabled && !props.dataBarEnabled) return out
  for (let i = 0; i < props.columns.length; i += 1) {
    const col = props.columns[i]
    const range = computeColumnNumericRange(sortedRows.value, col, i)
    if (range) out[col] = range
  }
  return out
})

const columnSparklines = computed<Record<string, SparklineSvgResult>>(() => {
  const out: Record<string, SparklineSvgResult> = {}
  if (!props.sparklineEnabled || sortedRows.value.length < 2) return out
  const sampleRows = sortedRows.value.slice(0, 60)
  for (let i = 0; i < props.columns.length; i += 1) {
    const col = props.columns[i]
    const vals = sampleRows.map((r) => getGridCellValue(r, col, i) as any)
    const spark = buildInlineSparklineSvgPoints(vals, { width: 48, height: 16, padding: 2 })
    if (spark.coords.length >= 2) out[col] = spark
  }
  return out
})

const getHeatmapBg = (colName: string, rawVal: unknown): string | undefined => {
  if (!props.heatmapEnabled) return undefined
  const range = columnNumericRanges.value[colName]
  if (!range) return undefined
  return computeColumnHeatmapStyle(rawVal, range.min, range.max)?.backgroundColor
}

const getCellDataBarWidth = (colName: string, rawVal: unknown): number | null => {
  if (!props.dataBarEnabled) return null
  const range = columnNumericRanges.value[colName]
  if (!range) return null
  return computeCellDataBarPct(rawVal, range.min, range.max)
}

const getLeftPinCellStyle = (pIdx: number, width: number, colName: string, rawVal: unknown) => {
  const base = getLeftPinStyle(pIdx, width, false)
  const bg = getHeatmapBg(colName, rawVal)
  return bg ? { ...base, backgroundColor: bg } : base
}

const getMiddleCellStyle = (width: number, colName: string, rawVal: unknown) => {
  const base: Record<string, string | number> = {
    width: `${width}px`,
    minWidth: `${width}px`,
    maxWidth: `${width}px`
  }
  const bg = getHeatmapBg(colName, rawVal)
  return bg ? { ...base, backgroundColor: bg } : base
}

const getRightPinCellStyle = (pIdx: number, width: number, colName: string, rawVal: unknown) => {
  const base = getRightPinStyle(pIdx, width, false)
  const bg = getHeatmapBg(colName, rawVal)
  return bg ? { ...base, backgroundColor: bg } : base
}

const getCellRaw = (row: GridRow, desc: OrderedColumnDescriptor): unknown =>
  getGridCellValue(row, desc.name, desc.origIndex)

const isCellNull = (val: unknown): boolean => isNullCell(val, nullOpts.value)
const isEmptyStr = (val: unknown): boolean => !isCellNull(val) && stringifyGridCell(val) === ''

const hasCellWsAnomaly = (val: unknown): boolean => {
  if (!showWhitespace.value) return false
  return inspectCellWhitespace(val, nullOpts.value).hasAnomaly
}

const renderCellText = (val: unknown): string => {
  if (showWhitespace.value) {
    const info = inspectCellWhitespace(val, nullOpts.value)
    return info.visualPreview.length > 160 ? `${info.visualPreview.slice(0, 160)}…` : info.visualPreview
  }
  const str = stringifyGridCell(val).replace(/\r?\n/g, ' ↵ ')
  return str.length > 160 ? `${str.slice(0, 160)}…` : str
}

const resolveMaskRule = (col: string): string => {
  if (props.getMaskRule) return props.getMaskRule(col) || ''
  return props.maskedColumns?.[col] || ''
}

const getHeaderTitle = (col: string): string => {
  const meta = props.columnMetaMap?.[col.toLowerCase()]
  const parts: string[] = [col]
  if (meta?.columnType || meta?.dataType) parts.push(String(meta.columnType || meta.dataType))
  if (meta?.columnKey === 'PRI') parts.push('主键')
  if (meta?.columnComment) parts.push(meta.columnComment)
  parts.push('点击排序 / Shift+点击多列排序 / 右键更多操作')
  return parts.join(' · ')
}

const getAriaSort = (col: string): 'ascending' | 'descending' | undefined => {
  if (sortSpecs.value.length === 0 || sortSpecs.value[0].column !== col) return undefined
  return sortSpecs.value[0].direction === 'asc' ? 'ascending' : 'descending'
}

const getSortBadge = (col: string): string => {
  const idx = sortSpecs.value.findIndex((s) => s.column === col)
  if (idx < 0) return ''
  const arrow = sortSpecs.value[idx].direction === 'asc' ? '↑' : '↓'
  return sortSpecs.value.length > 1 ? `${idx + 1}${arrow}` : arrow
}

const handleHeaderSortClick = (e: MouseEvent, col: string) => {
  sortSpecs.value = toggleMultiColumnSort(sortSpecs.value, col, e.shiftKey)
  announce(`已按 ${col} 更新排序，共 ${sortedRows.value.length} 行`)
}

const isRowInSelection = (rowIdx: number): boolean => {
  const b = normalizedSelection.value
  return Boolean(b && rowIdx >= b.minRow && rowIdx <= b.maxRow)
}

const getCellClassList = (
  rowIdx: number,
  colDisplayIdx: number,
  colName: string,
  rawVal: unknown,
  edge: '' | 'left-edge' | 'right-edge'
) => ({
  'is-selected-cell': isCellInSelection(rowIdx, colDisplayIdx, normalizedSelection.value),
  'is-masked-cell': Boolean(resolveMaskRule(colName)),
  'is-null-cell': isCellNull(rawVal),
  'wvg-pin-edge-left': edge === 'left-edge',
  'wvg-pin-edge-right': edge === 'right-edge'
})

const handleCellMouseDown = (e: MouseEvent, rowIdx: number, colDisplayIdx: number) => {
  closeHeaderMenu()
  if (e.shiftKey && selectionRange.value) {
    selectionRange.value = {
      start: selectionRange.value.start,
      end: { row: rowIdx, col: colDisplayIdx }
    }
    return
  }
  selectionRange.value = {
    start: { row: rowIdx, col: colDisplayIdx },
    end: { row: rowIdx, col: colDisplayIdx }
  }
  isDraggingSelection.value = true
}

const handleCellMouseEnter = (rowIdx: number, colDisplayIdx: number) => {
  if (!isDraggingSelection.value || !selectionRange.value) return
  selectionRange.value = {
    start: selectionRange.value.start,
    end: { row: rowIdx, col: colDisplayIdx }
  }
}

const selectEntireRow = (rowIdx: number, shiftKey: boolean) => {
  if (orderedColumns.value.length === 0) return
  if (shiftKey && selectionRange.value) {
    selectionRange.value = {
      start: { row: selectionRange.value.start.row, col: 0 },
      end: { row: rowIdx, col: orderedColumns.value.length - 1 }
    }
  } else {
    selectionRange.value = {
      start: { row: rowIdx, col: 0 },
      end: { row: rowIdx, col: orderedColumns.value.length - 1 }
    }
  }
}

const handleGlobalMouseUp = () => {
  isDraggingSelection.value = false
}

// 列宽拖拽与双击自适应
let resizingState: { col: string; startX: number; startW: number } | null = null

const startColResize = (e: MouseEvent, col: string) => {
  resizingState = { col, startX: e.clientX, startW: getColWidth(col) }
  window.addEventListener('mousemove', onColResizeMove)
  window.addEventListener('mouseup', onColResizeUp)
}

const onColResizeMove = (e: MouseEvent) => {
  if (!resizingState) return
  const nextW = Math.max(72, Math.min(540, resizingState.startW + (e.clientX - resizingState.startX)))
  columnWidths[resizingState.col] = Math.round(nextW)
}

const onColResizeUp = () => {
  resizingState = null
  window.removeEventListener('mousemove', onColResizeMove)
  window.removeEventListener('mouseup', onColResizeUp)
}

const autoFitSingleColumn = (col: string) => {
  const idx = props.columns.indexOf(col)
  if (idx < 0) return
  columnWidths[col] = estimateAutoFitColumnWidth(col, sortedRows.value, idx)
}

const autoFitAllColumns = () => {
  props.columns.forEach((col, idx) => {
    columnWidths[col] = estimateAutoFitColumnWidth(col, sortedRows.value, idx)
  })
  ElMessage.success('已自适应调整全部列宽')
}

// 右键菜单：复制列名 / 固定左或右
const openHeaderMenu = (e: MouseEvent, col: string, displayIndex: number) => {
  cellMenu.visible = false
  const vw = typeof window !== 'undefined' ? window.innerWidth : 1280
  const vh = typeof window !== 'undefined' ? window.innerHeight : 800
  headerMenu.column = col
  headerMenu.displayIndex = displayIndex
  headerMenu.x = Math.min(e.clientX, vw - 220)
  headerMenu.y = Math.min(e.clientY, vh - 290)
  headerMenu.visible = true
}

const openCellMenu = (e: MouseEvent, rowIndex: number, col: string, rawVal: unknown, row: GridRow) => {
  headerMenu.visible = false
  const vw = typeof window !== 'undefined' ? window.innerWidth : 1280
  const vh = typeof window !== 'undefined' ? window.innerHeight : 800
  cellMenu.rowIndex = rowIndex
  cellMenu.column = col
  cellMenu.rawValue = rawVal
  cellMenu.row = row
  cellMenu.x = Math.min(e.clientX, vw - 230)
  cellMenu.y = Math.min(e.clientY, vh - 210)
  cellMenu.visible = true
}

const closeHeaderMenu = () => {
  headerMenu.visible = false
  cellMenu.visible = false
}

const clearSortAndCloseMenu = () => {
  sortSpecs.value = []
  closeHeaderMenu()
}

const handleCellMenuDrillRelated = () => {
  const row = cellMenu.row
  const col = cellMenu.column
  const val = cellMenu.rawValue
  const idx = cellMenu.rowIndex
  closeHeaderMenu()
  if (row && col) {
    emit('drill-related-rows', { column: col, value: val, row, rowIndex: idx })
  }
}

const toPlainRowRecord = (row?: GridRow | null): Record<string, unknown> | null => {
  if (!row) return null
  if (!Array.isArray(row) && typeof row === 'object') return row as Record<string, unknown>
  const out: Record<string, unknown> = {}
  props.columns.forEach((c, idx) => {
    out[c] = Array.isArray(row) ? row[idx] : undefined
  })
  return out
}

const handleCellMenuInspect = () => {
  const idx = cellMenu.rowIndex
  const col = cellMenu.column
  const val = cellMenu.rawValue
  const row = cellMenu.row
  closeHeaderMenu()
  openCellInspector(idx, col, val, row)
}

const handleCellMenuJsonTree = () => {
  const col = cellMenu.column
  const val = cellMenu.rawValue
  const rowRec = toPlainRowRecord(cellMenu.row)
  closeHeaderMenu()
  emit('open-json-tree', { column: col, rawValue: val, rowData: rowRec })
}

const toggleTransposePanel = () => {
  showTransposePanel.value = !showTransposePanel.value
}

const handleInspectFromTranspose = (payload: { originalRowIdx: number; colName: string; rawValue: unknown }) => {
  const row = sortedRows.value[payload.originalRowIdx] || null
  openCellInspector(payload.originalRowIdx, payload.colName, payload.rawValue, row)
}

const handleCustomExtractorCommand = async (cmd: string) => {
  if (!props.exportAllowed) {
    ElMessage.warning('当前实例未开放数据导出或复制权限')
    return
  }
  const { cols, rows } = extractTargetSlice()
  if (cols.length === 0 || rows.length === 0) return
  const fmt = cmd as CustomDataExtractorFormat
  const rawOutput = extractDataWithFormat(fmt, cols, rows, {
    tableName: props.tableNameHint || 'QueryResult',
    treatStringNull: props.treatStringNull
  })
  const watermarked = embedBlindWatermark(rawOutput, {
    username: props.watermarkUser || 'anonymous',
    tenantId: props.watermarkTenant || '1',
    sourceTag: `web_grid_ext_${fmt}`
  })
  const ok = await writeClipboard(watermarked)
  if (ok) {
    const label = CUSTOM_DATA_EXTRACTOR_SPECS.find((s) => s.format === fmt)?.label || fmt
    ElMessage.success(`已提取并复制为 ${label}（含溯源盲水印）`)
  } else {
    ElMessage.error('写入剪贴板失败')
  }
}

const openJsonTreeFromInspector = () => {
  if (!inspectedCell.value) return
  const col = inspectedCell.value.column
  const rawVal = inspectedRawValue.value
  inspectorVisible.value = false
  emit('open-json-tree', { column: col, rawValue: rawVal, rowData: inspectedRowData.value })
}

const handleCellMenuCopy = async () => {
  const val = cellMenu.rawValue
  closeHeaderMenu()
  if (!props.exportAllowed) return
  const text = isCellNull(val) ? 'NULL' : stringifyGridCell(val)
  const watermarked = embedBlindWatermark(text, {
    username: props.watermarkUser || 'anonymous',
    tenantId: props.watermarkTenant || '1',
    sourceTag: 'web_grid_cell_ctx'
  })
  const ok = await writeClipboard(watermarked)
  if (ok) ElMessage.success('已复制单元格值（含溯源盲水印）')
}

const handleCellMenuPinResult = () => {
  closeHeaderMenu()
  handlePinCurrentResult()
}

const isColumnPinned = (col: string) =>
  pinnedLeftCols.value.includes(col) || pinnedRightCols.value.includes(col)

const pinColumn = (col: string, side: 'left' | 'right') => {
  pinnedLeftCols.value = pinnedLeftCols.value.filter((c) => c !== col)
  pinnedRightCols.value = pinnedRightCols.value.filter((c) => c !== col)
  if (side === 'left') {
    pinnedLeftCols.value = [...pinnedLeftCols.value, col]
  } else {
    pinnedRightCols.value = [...pinnedRightCols.value, col]
  }
  closeHeaderMenu()
}

const unpinColumn = (col: string) => {
  pinnedLeftCols.value = pinnedLeftCols.value.filter((c) => c !== col)
  pinnedRightCols.value = pinnedRightCols.value.filter((c) => c !== col)
  closeHeaderMenu()
}

const clearAllPins = () => {
  pinnedLeftCols.value = []
  pinnedRightCols.value = []
}

const getTargetColumnNamesForHeaderCopy = (): string[] => {
  const b = normalizedSelection.value
  if (b && b.maxCol > b.minCol && headerMenu.displayIndex >= b.minCol && headerMenu.displayIndex <= b.maxCol) {
    return orderedColumns.value.slice(b.minCol, b.maxCol + 1).map((d) => d.name)
  }
  return [headerMenu.column]
}

const writeClipboard = async (text: string): Promise<boolean> => {
  try {
    if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text)
      return true
    }
  } catch {
    // fallback below
  }
  if (typeof document === 'undefined') return false
  const ta = document.createElement('textarea')
  ta.value = text
  ta.setAttribute('readonly', '')
  ta.style.cssText = 'position:fixed;inset-block-start:-9999px;opacity:0'
  document.body.appendChild(ta)
  ta.select()
  try {
    return document.execCommand('copy')
  } finally {
    ta.remove()
  }
}

const announce = (msg: string) => {
  if (announcementTimer) clearTimeout(announcementTimer)
  statusAnnouncement.value = msg
  announcementTimer = setTimeout(() => {
    statusAnnouncement.value = ''
  }, 2400)
}

const copyHeaderColumnNames = async (mode: 'plain' | 'comma' | 'quoted') => {
  const names = getTargetColumnNamesForHeaderCopy()
  const text = formatColumnNamesCopy(names, mode)
  closeHeaderMenu()
  const ok = await writeClipboard(text)
  if (ok) {
    ElMessage.success(`已复制 ${names.length} 个列名`)
  } else {
    ElMessage.error('复制失败，请检查剪贴板权限')
  }
}

const extractTargetSlice = (): { cols: string[]; rows: unknown[][] } => {
  const b = normalizedSelection.value
  const hasMultiSelection = Boolean(b && (b.maxRow > b.minRow || b.maxCol > b.minCol))
  if (b && hasMultiSelection) {
    const sliceDescs = orderedColumns.value.slice(b.minCol, b.maxCol + 1)
    const sliceRows: unknown[][] = []
    for (let r = b.minRow; r <= b.maxRow; r += 1) {
      const row = sortedRows.value[r]
      sliceRows.push(sliceDescs.map((d) => getGridCellValue(row, d.name, d.origIndex)))
    }
    return { cols: sliceDescs.map((d) => d.name), rows: sliceRows }
  }
  const allDescs = orderedColumns.value
  const allRows = sortedRows.value.map((row) =>
    allDescs.map((d) => getGridCellValue(row, d.name, d.origIndex))
  )
  return { cols: allDescs.map((d) => d.name), rows: allRows }
}

const handleCopyFormat = async (format: GridCopyFormat) => {
  if (!props.exportAllowed) {
    ElMessage.warning('当前实例未开放数据导出或复制权限')
    return
  }
  const { cols, rows } = extractTargetSlice()
  if (cols.length === 0 || rows.length === 0) return
  const rawOutput = formatGridRowsAs(format, cols, rows, props.tableNameHint || 'QueryResult')
  const watermarked = embedBlindWatermark(rawOutput, {
    username: props.watermarkUser || 'anonymous',
    tenantId: props.watermarkTenant || '1',
    sourceTag: `web_grid_${format}`
  })
  const ok = await writeClipboard(watermarked)
  if (ok) {
    const msg = `已复制 ${rows.length} 行 × ${cols.length} 列（${format.toUpperCase()} · 含溯源盲水印）`
    announce(msg)
    ElMessage.success(msg)
  } else {
    ElMessage.error('写入剪贴板失败，请检查浏览器权限')
  }
}

const handleKeyboardCopy = async () => {
  if (!props.exportAllowed) {
    ElMessage.warning('当前实例未开放数据导出或复制权限')
    return
  }
  const b = normalizedSelection.value
  if (!b) return
  const sliceDescs = orderedColumns.value.slice(b.minCol, b.maxCol + 1)
  const lines: string[] = []
  for (let r = b.minRow; r <= b.maxRow; r += 1) {
    const row = sortedRows.value[r]
    lines.push(
      sliceDescs
        .map((d) => {
          const val = getGridCellValue(row, d.name, d.origIndex)
          return isCellNull(val) ? '' : stringifyGridCell(val).replace(/[\t\r\n]+/g, ' ')
        })
        .join('\t')
    )
  }
  const watermarked = embedBlindWatermark(lines.join('\n'), {
    username: props.watermarkUser || 'anonymous',
    tenantId: props.watermarkTenant || '1',
    sourceTag: 'web_grid_range_tsv'
  })
  const ok = await writeClipboard(watermarked)
  if (ok) {
    ElMessage.success(`已复制选区 ${selectionSummaryLabel.value}（含溯源盲水印）`)
  }
}

const togglePivotPanel = () => {
  showPivotPanel.value = !showPivotPanel.value
  if (showPivotPanel.value && !pivotGroupCol.value && props.columns.length > 0) {
    pivotGroupCol.value = props.columns[0]
    pivotValueCol.value = props.columns[props.columns.length > 1 ? 1 : 0]
  }
}

const runBinaryInspection = async (rawVal: unknown) => {
  inspectedRawValue.value = rawVal
  const fieldMap = parseCustomProtoFieldMap(protoFieldMapInput.value)
  try {
    inspectedBinary.value = await inspectBinaryPayload(rawVal, fieldMap)
  } catch {
    inspectedBinary.value = null
  }
}

const redecodeCurrentProtobuf = () => {
  void runBinaryInspection(inspectedRawValue.value)
}

const copyDecodedBinaryText = async () => {
  if (!inspectedBinary.value?.decodedText || !props.exportAllowed) return
  const watermarked = embedBlindWatermark(inspectedBinary.value.decodedText, {
    username: props.watermarkUser || 'anonymous',
    tenantId: props.watermarkTenant || '1',
    sourceTag: 'web_grid_binary_decoded'
  })
  const ok = await writeClipboard(watermarked)
  if (ok) ElMessage.success('已复制解码结果（含溯源盲水印）')
}

const openCellInspector = (rowIndex: number, column: string, rawVal: unknown, rowObj?: GridRow | null) => {
  inspectedRowData.value = toPlainRowRecord(rowObj ?? sortedRows.value[rowIndex] ?? null)
  const wsInfo = inspectCellWhitespace(rawVal, nullOpts.value)
  inspectedBinary.value = null
  if (wsInfo.isNull) {
    inspectedRawValue.value = null
    inspectedCell.value = {
      rowNo: rowIndex + 1,
      column,
      isNull: true,
      isJson: false,
      valueType: 'NULL',
      charLength: 0,
      rawText: '',
      prettyText: '',
      wsInfo,
      geoPreview: null
    }
    inspectorViewMode.value = 'raw'
    inspectorVisible.value = true
    return
  }

  const rawText = stringifyGridCell(rawVal)
  let isJson = false
  let prettyText = rawText
  if (typeof rawVal === 'object') {
    isJson = true
    prettyText = JSON.stringify(rawVal, null, 2)
  } else if (typeof rawVal === 'string') {
    const trimmed = rawVal.trim()
    if ((trimmed.startsWith('{') && trimmed.endsWith('}')) || (trimmed.startsWith('[') && trimmed.endsWith(']'))) {
      try {
        const parsed = JSON.parse(trimmed)
        if (parsed && typeof parsed === 'object') {
          isJson = true
          prettyText = JSON.stringify(parsed, null, 2)
        }
      } catch {
        // plain string
      }
    }
  }

  const geoPreview = extractGeoSvgPreview(rawVal, 420, 220, 18)

  inspectedCell.value = {
    rowNo: rowIndex + 1,
    column,
    isNull: false,
    isJson,
    valueType: isJson ? 'JSON' : typeof rawVal === 'number' ? 'NUMBER' : typeof rawVal === 'boolean' ? 'BOOLEAN' : 'TEXT',
    charLength: rawText.length,
    rawText,
    prettyText,
    wsInfo,
    geoPreview
  }
  inspectorViewMode.value = isJson ? 'pretty' : 'raw'
  inspectorVisible.value = true
  void runBinaryInspection(rawVal)
}

const copyInspectedCell = async () => {
  if (!inspectedCell.value || !props.exportAllowed) return
  const baseText = inspectedCell.value.isNull
    ? 'NULL'
    : inspectedCell.value.isJson && inspectorViewMode.value === 'pretty'
      ? inspectedCell.value.prettyText
      : inspectedCell.value.rawText
  const watermarked = embedBlindWatermark(baseText, {
    username: props.watermarkUser || 'anonymous',
    tenantId: props.watermarkTenant || '1',
    sourceTag: 'web_grid_cell'
  })
  const ok = await writeClipboard(watermarked)
  if (ok) ElMessage.success('已复制单元格内容（含溯源盲水印）')
}

const formatNumber = (n: number): string => {
  if (!Number.isFinite(n)) return '—'
  if (Number.isInteger(n)) return n.toLocaleString()
  return Number(n.toFixed(4)).toLocaleString(undefined, { maximumFractionDigits: 4 })
}

const syncViewportDims = () => {
  const el = scrollViewportRef.value
  if (!el) return
  if (el.clientHeight > 0) viewportHeight.value = el.clientHeight
  if (el.clientWidth > 0) viewportWidth.value = el.clientWidth
}

const handleScroll = () => {
  const el = scrollViewportRef.value
  if (!el || rafId !== null) return
  rafId = requestAnimationFrame(() => {
    rafId = null
    if (!scrollViewportRef.value) return
    scrollTop.value = scrollViewportRef.value.scrollTop
    scrollLeft.value = scrollViewportRef.value.scrollLeft
    syncViewportDims()
  })
}

watch(
  () => [props.rows, props.columns],
  () => {
    selectionRange.value = null
    scrollTop.value = 0
    scrollLeft.value = 0
    if (scrollViewportRef.value) {
      scrollViewportRef.value.scrollTop = 0
      scrollViewportRef.value.scrollLeft = 0
    }
    if (props.columns.length > 0 && !props.columns.includes(pivotGroupCol.value)) {
      pivotGroupCol.value = props.columns[0]
      pivotValueCol.value = props.columns[props.columns.length > 1 ? 1 : 0]
    }
  }
)

watch(
  () => props.maxHeight,
  (val) => {
    viewportHeight.value = val
  }
)

let resizeObserver: ResizeObserver | null = null

onMounted(() => {
  syncViewportDims()
  window.addEventListener('mouseup', handleGlobalMouseUp)
  window.addEventListener('click', closeHeaderMenu)
  if (typeof ResizeObserver !== 'undefined' && scrollViewportRef.value) {
    resizeObserver = new ResizeObserver(syncViewportDims)
    resizeObserver.observe(scrollViewportRef.value)
  }
})

onBeforeUnmount(() => {
  window.removeEventListener('mouseup', handleGlobalMouseUp)
  window.removeEventListener('click', closeHeaderMenu)
  window.removeEventListener('mousemove', onColResizeMove)
  window.removeEventListener('mouseup', onColResizeUp)
  if (resizeObserver) resizeObserver.disconnect()
  if (rafId !== null) cancelAnimationFrame(rafId)
  if (announcementTimer) clearTimeout(announcementTimer)
})
</script>

<style scoped>
.wvg-root {
  display: flex;
  flex-direction: column;
  border: 1px solid var(--c-border);
  border-radius: 8px;
  background: var(--c-surface);
  overflow: hidden;
  contain: layout style;
}

.wvg-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 8px 12px;
  background: var(--c-muted-bg);
  border-bottom: 1px solid var(--c-border);
}

.wvg-toolbar-left,
.wvg-toolbar-right {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.wvg-meta-count {
  font-size: 12px;
  color: var(--c-text-3);
}

.wvg-wm-tag {
  cursor: help;
}

.wvg-sr-live {
  position: absolute;
  width: 1px;
  height: 1px;
  overflow: hidden;
  clip-path: inset(50%);
  white-space: nowrap;
}

.wvg-pivot-panel {
  border-bottom: 1px solid var(--c-border);
  background: var(--c-subtle);
  padding: 10px 12px;
}

.wvg-pivot-controls {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 8px;
}

.wvg-pivot-title {
  font-size: 12.5px;
  font-weight: 700;
  color: var(--c-text);
}

.wvg-pivot-meta {
  font-size: 12px;
  color: var(--c-text-3);
  margin-left: auto;
}

.wvg-pivot-table-wrap {
  max-height: 180px;
  overflow: auto;
  border: 1px solid var(--c-border);
  border-radius: 6px;
  background: var(--c-surface);
}

.wvg-pivot-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
}

.wvg-pivot-table th,
.wvg-pivot-table td {
  padding: 5px 10px;
  border-bottom: 1px solid var(--c-subtle);
  text-align: left;
}

.wvg-pivot-table th {
  position: sticky;
  top: 0;
  background: var(--c-muted-bg);
  font-weight: 600;
  color: var(--c-text-2);
}

.wvg-mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}

.wvg-num {
  text-align: right;
  font-variant-numeric: tabular-nums;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}

.wvg-bar-cell {
  display: flex;
  align-items: center;
  gap: 8px;
}

.wvg-bar-track {
  flex: 1;
  height: 7px;
  border-radius: 999px;
  background: var(--c-subtle);
  overflow: hidden;
}

.wvg-bar-fill {
  height: 100%;
  background: var(--c-accent);
  border-radius: 999px;
}

.wvg-bar-pct {
  width: 44px;
  text-align: right;
  font-size: 11px;
  color: var(--c-text-3);
  font-variant-numeric: tabular-nums;
}

.wvg-viewport {
  position: relative;
  overflow: auto;
  width: 100%;
  background: var(--c-surface);
  will-change: scroll-position;
  outline: none;
}

.wvg-viewport:focus-visible {
  box-shadow: inset 0 0 0 2px var(--c-accent);
}

.wvg-empty {
  padding: 36px 16px;
  text-align: center;
  font-size: 13px;
  color: var(--c-text-3);
}

.wvg-table {
  border-collapse: separate;
  border-spacing: 0;
  table-layout: fixed;
  font-size: 12.5px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}

.wvg-table thead {
  position: sticky;
  inset-block-start: 0;
  z-index: 4;
}

.wvg-th {
  height: 36px;
  padding: 0;
  background: var(--c-muted-bg);
  color: var(--c-text-2);
  font-weight: 600;
  text-align: left;
  border-bottom: 1px solid var(--c-border);
  border-right: 1px solid var(--c-border);
  user-select: none;
  box-sizing: border-box;
}

.wvg-th-inner {
  position: relative;
  display: flex;
  align-items: center;
  height: 100%;
  width: 100%;
}

.wvg-sort-trigger {
  flex: 1;
  min-width: 0;
  min-height: 34px;
  padding: 0 12px 0 8px;
  border: none;
  background: transparent;
  color: inherit;
  font: inherit;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  cursor: pointer;
  text-align: left;
}

.wvg-sort-trigger:focus-visible {
  outline: 2px solid var(--c-accent);
  outline-offset: -2px;
}

.wvg-col-label-wrap {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  min-width: 0;
  overflow: hidden;
}

.wvg-col-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.wvg-mask-chip {
  flex-shrink: 0;
  font-size: 10px;
  padding: 1px 4px;
  border-radius: 3px;
  background: var(--c-warning-soft);
  color: var(--c-warning);
  border: 1px solid var(--c-warning-border);
}

.wvg-sort-badge {
  flex-shrink: 0;
  font-size: 11px;
  font-weight: 700;
  color: var(--c-accent);
}

.wvg-col-resizer {
  position: absolute;
  top: 0;
  right: -2px;
  width: 6px;
  height: 100%;
  cursor: col-resize;
  z-index: 2;
}

.wvg-col-resizer:hover {
  background: var(--c-accent);
  opacity: 0.55;
}

.wvg-idx-col {
  text-align: center !important;
  color: var(--c-text-3);
  font-size: 11.5px;
  background: var(--c-muted-bg) !important;
  cursor: pointer;
  user-select: none;
}

.wvg-idx-col.is-row-active {
  background: var(--c-accent-soft) !important;
  color: var(--c-accent);
  font-weight: 700;
}

.wvg-sticky-left,
.wvg-sticky-right {
  position: sticky;
}

.wvg-pin-edge-left {
  box-shadow: 2px 0 4px rgba(15, 23, 42, 0.08);
}

.wvg-pin-edge-right {
  box-shadow: -2px 0 4px rgba(15, 23, 42, 0.08);
}

.wvg-spacer-cell {
  padding: 0 !important;
  border: none !important;
  background: transparent !important;
}

.wvg-td {
  height: 32px;
  padding: 0 8px;
  border-bottom: 1px solid var(--c-subtle);
  border-right: 1px solid var(--c-subtle);
  background: var(--c-surface);
  color: var(--c-text);
  white-space: nowrap;
  overflow: hidden;
  user-select: none;
  box-sizing: border-box;
  vertical-align: middle;
}

.wvg-tr.is-striped .wvg-td {
  background: var(--c-muted-bg);
}

.wvg-tr:hover .wvg-td {
  background: color-mix(in srgb, var(--c-accent-soft) 55%, var(--c-surface));
}

.wvg-td.is-selected-cell {
  background: var(--c-accent-soft) !important;
  box-shadow: inset 0 0 0 1px var(--c-accent);
}

.wvg-td.is-masked-cell .wvg-cell-text {
  color: var(--c-warning);
}

.wvg-cell-content {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
  width: 100%;
  overflow: hidden;
}

.wvg-cell-databar {
  position: absolute;
  inset-block: 3px;
  inset-inline-start: 0;
  background: color-mix(in srgb, var(--c-accent) 18%, transparent);
  border-radius: 3px;
  pointer-events: none;
  z-index: 0;
}

.wvg-cell-text {
  position: relative;
  z-index: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  flex: 1;
  min-width: 0;
}

.wvg-header-spark {
  flex-shrink: 0;
  display: inline-block;
  margin-left: 4px;
}

.wvg-null-badge {
  display: inline-block;
  padding: 1px 5px;
  border-radius: 4px;
  font-size: 11px;
  font-style: italic;
  color: var(--c-text-4);
  background: var(--c-subtle);
}

.wvg-empty-str-badge {
  display: inline-block;
  padding: 1px 5px;
  border-radius: 4px;
  font-size: 11px;
  color: var(--c-warning);
  background: var(--c-warning-soft);
  border: 1px dashed var(--c-warning-border);
}

.wvg-ws-dot {
  flex-shrink: 0;
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--c-danger);
}

.wvg-inspect-btn {
  flex-shrink: 0;
  opacity: 0;
  border: none;
  background: transparent;
  color: var(--c-text-3);
  cursor: pointer;
  padding: 0 3px;
  font-size: 12px;
  line-height: 1;
}

.wvg-td:hover .wvg-inspect-btn {
  opacity: 1;
}

.wvg-inspect-btn:hover {
  color: var(--c-accent);
}

.wvg-stats-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 6px 12px;
  background: var(--c-muted-bg);
  border-top: 1px solid var(--c-border);
  font-size: 12px;
}

.wvg-hint-tip {
  color: var(--c-text-3);
  font-size: 11.5px;
}

.wvg-stats-metrics {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.wvg-metric-chip {
  padding: 2px 7px;
  border-radius: 4px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  color: var(--c-text-2);
  font-variant-numeric: tabular-nums;
}

.wvg-metric-chip.is-accent {
  border-color: var(--c-accent-border);
  background: var(--c-accent-soft);
  color: var(--c-accent);
}

.wvg-context-menu {
  position: fixed;
  z-index: 3000;
  min-width: 196px;
  padding: 6px;
  border-radius: 8px;
  background: var(--c-surface);
  border: 1px solid var(--c-border-strong);
  box-shadow: 0 10px 28px rgba(15, 23, 42, 0.16);
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.wvg-menu-header {
  padding: 4px 8px 6px;
  font-size: 11.5px;
  font-weight: 700;
  color: var(--c-text-3);
  border-bottom: 1px solid var(--c-border);
  margin-bottom: 3px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}

.wvg-menu-item {
  width: 100%;
  text-align: left;
  border: none;
  background: transparent;
  color: var(--c-text);
  font-size: 12.5px;
  padding: 6px 10px;
  border-radius: 5px;
  cursor: pointer;
}

.wvg-menu-item:hover {
  background: var(--c-accent-soft);
  color: var(--c-accent);
}

.wvg-menu-sep {
  height: 1px;
  background: var(--c-border);
  margin: 3px 0;
}

.wvg-inspector {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.wvg-inspector-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
}

.wvg-meta-pair {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12.5px;
}

.wvg-meta-k {
  color: var(--c-text-3);
}

.wvg-meta-v {
  font-weight: 600;
  color: var(--c-text);
}

.wvg-meta-len {
  color: var(--c-text-3);
  font-size: 12px;
}

.wvg-ws-diag-strip {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.wvg-geo-card {
  border: 1px solid var(--c-border);
  border-radius: 8px;
  overflow: hidden;
  background: var(--c-surface);
}

.wvg-geo-card-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 8px 12px;
  font-size: 12px;
  font-weight: 600;
  color: var(--c-text-2);
  background: var(--c-muted-bg);
  border-bottom: 1px solid var(--c-border);
}

.wvg-geo-stat {
  font-weight: 500;
  color: var(--c-text-3);
}

.wvg-geo-svg {
  display: block;
  width: 100%;
  height: 210px;
}

.wvg-geo-bg {
  fill: var(--c-muted-bg);
}

.wvg-geo-path {
  fill: color-mix(in srgb, var(--c-accent) 22%, transparent);
  stroke: var(--c-accent);
  stroke-width: 2;
  stroke-linejoin: round;
  stroke-linecap: round;
}

.wvg-geo-point {
  fill: var(--c-danger);
  stroke: #ffffff;
  stroke-width: 1.5;
}

.wvg-geo-bbox {
  padding: 6px 12px;
  font-size: 11.5px;
  color: var(--c-text-3);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  border-top: 1px solid var(--c-border);
}

.wvg-inspector-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.wvg-inspector-null {
  padding: 20px;
  text-align: center;
  border-radius: 6px;
  background: var(--c-muted-bg);
  color: var(--c-text-3);
  font-size: 13px;
}

.wvg-inspector-pre {
  margin: 0;
  padding: 12px;
  border-radius: 8px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12.5px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 460px;
  overflow: auto;
}

.wvg-bin-card {
  border: 1px solid var(--c-accent-border, #bfdbfe);
  border-radius: 8px;
  padding: 10px 12px;
  background: var(--c-surface);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.wvg-bin-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.wvg-bin-sum {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--c-text);
}

.wvg-bin-body {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.wvg-jwt-badges {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.wvg-bin-note {
  font-size: 12px;
  color: var(--c-text-2);
}

.wvg-proto-map-row {
  margin-bottom: 2px;
}

.wvg-bin-pre {
  margin: 0;
  padding: 10px;
  border-radius: 6px;
  background: #0f172a;
  color: #e2e8f0;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 260px;
  overflow: auto;
}

.wvg-bin-img {
  max-width: 100%;
  max-height: 240px;
  object-fit: contain;
  border-radius: 6px;
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
}

.wvg-bin-hex {
  font-size: 11px;
  color: var(--c-text-3);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  word-break: break-all;
}
</style>
