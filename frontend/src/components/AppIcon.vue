<script setup>
defineProps({ name: { type: String, default: 'target' }, size: { type: [Number, String], default: 20 } })
const paths = {
  target: ['M12 3v3m0 12v3M3 12h3m12 0h3', 'M19 12a7 7 0 1 1-7-7', 'M15 12a3 3 0 1 1-3-3'],
  grid: ['M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z'],
  file: ['M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z', 'M14 2v6h6M8 13h8M8 17h5'],
  book: ['M4 3h14a2 2 0 0 1 2 2v16H6a3 3 0 0 1-3-3V6a3 3 0 0 1 3-3', 'M3 17h17M8 7h8M8 11h5'],
  activity: ['M3 12h4l3-8 4 16 3-8h4'],
  search: ['M21 21l-5-5', 'M18 10a8 8 0 1 1-16 0 8 8 0 0 1 16 0'],
  spark: ['M12 3l2.5 6.5L21 12l-6.5 2.5L12 21l-2.5-6.5L3 12l6.5-2.5z'],
  refresh: ['M20 7v5h-5M4 17v-5h5', 'M6 7a7 7 0 0 1 12-2l2 2M4 17l2 2a7 7 0 0 0 12-2'],
  download: ['M12 3v12m-5-5 5 5 5-5M4 16v5h16v-5'],
  check: ['M5 12l4 4L19 6'],
  chevron: ['M9 5l7 7-7 7'],
  external: ['M15 3h6v6m0-6L10 14M11 3H5a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2v-6'],
  clock: ['M12 8v4l3 2', 'M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0'],
  shield: ['M12 3l8 3v6c0 5-8 9-8 9s-8-4-8-9V6z', 'M8 12l3 3 5-6'],
  info: ['M12 11v6M12 7h.01', 'M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0'],
  close: ['M6 6l12 12M6 18 18 6'],
  flask: ['M9 3h6M10 3v7l-6 9a1 1 0 0 0 1 2h14a1 1 0 0 0 1-2l-6-9V3M7 16h10'],
  edit: ['M15 5l4 4M4 20l4-1L20 7a2.8 2.8 0 0 0-4-4L4 15z'],
  print: ['M7 8V3h10v5M7 17H3V9h18v8h-4M7 14h10v7H7z'],
}
</script>

<template>
  <svg :width="size" :height="size" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
    <path v-for="(path, index) in (paths[name] || paths.target)" :key="index" :d="path" />
  </svg>
</template>
