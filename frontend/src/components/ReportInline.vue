<script setup>
defineProps({ tokens: { type: Array, required: true } })
</script>

<template>
  <template v-for="(token, index) in tokens" :key="index">
    <span v-if="token.type === 'text'">{{ token.text }}</span>
    <a v-else-if="token.reference.url" class="report-citation" :href="token.reference.url" :title="token.reference.title" :aria-label="`引用 ${token.reference.number}：${token.reference.label}`" target="_blank" rel="noopener noreferrer">[{{ token.reference.number }}]</a>
    <span v-else class="report-citation missing" tabindex="0" :title="token.reference.title" :aria-label="`引用 ${token.reference.number}：${token.reference.label}，暂无可追溯链接`">[{{ token.reference.number }}]</span>
  </template>
</template>
