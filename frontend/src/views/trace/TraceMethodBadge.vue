<template>
  <span class="inline-block shrink-0 rounded px-1.5 py-px font-mono text-[10.5px] font-bold tracking-wide" :class="cls">
    {{ method }}
  </span>
</template>

<script setup>
import { computed } from 'vue'

const props = defineProps({
  method: { type: String, default: 'GET' }
})

const cls = computed(() => {
  switch ((props.method || '').toUpperCase()) {
    case 'GET':
      return 'bg-blue-100 text-blue-700'
    case 'POST':
      return 'bg-emerald-100 text-emerald-700'
    case 'PUT':
      return 'bg-amber-100 text-amber-700'
    case 'DELETE':
      return 'bg-red-100 text-red-700'
    default:
      return 'bg-gray-100 text-gray-600'
  }
})
</script>
