<script setup>
import { computed } from 'vue'
import ReportInline from './ReportInline.vue'
import { createReportBlocks } from '../services/reportBlocks.js'

const props = defineProps({ tokens: { type: Array, required: true } })
const blocks = computed(() => createReportBlocks(props.tokens))
</script>

<template>
  <div class="report-body">
    <template v-for="(block, index) in blocks" :key="index">
      <div v-if="block.type === 'table'" class="report-table-scroll" role="region" :aria-label="`报告表格 ${index + 1}，可横向滚动`" tabindex="0">
        <table class="report-table">
          <thead><tr><th v-for="(cell, column) in block.headers" :key="column" scope="col" :style="{ textAlign: block.alignments[column] }"><ReportInline :tokens="cell" /></th></tr></thead>
          <tbody><tr v-for="(row, rowIndex) in block.rows" :key="rowIndex"><td v-for="(cell, column) in row" :key="column" :style="{ textAlign: block.alignments[column] }"><ReportInline :tokens="cell" /></td></tr></tbody>
        </table>
      </div>
      <div v-else class="report-text"><ReportInline :tokens="block.tokens" /></div>
    </template>
  </div>
</template>
