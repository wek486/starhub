<script setup lang="ts">
import Art from '../Art.vue'
import Photo from '../Photo.vue'
// Listing image of a conversation or card: the uploaded photo when there is one, else the illustration.
defineProps<{ listing: string; image: string | null; alt: string }>()
</script>
<template>
  <span class="thumb"
    ><Photo v-if="image" :id="image" :alt="alt" /><Art v-else :id="listing"
  /></span>
</template>
