<script setup lang="ts">
import { computed } from 'vue'
const props = defineProps<{ id: string }>()
const index = computed(
  () =>
    (({ 201: 3, 202: 4 }) as Record<string, number>)[props.id] ??
    Number(props.id) - 100,
)
const colors = [
  '#e8eef7',
  '#dae9ff',
  '#f9e3cb',
  '#e0efe7',
  '#fff0bd',
  '#fbe2d9',
  '#d9efeb',
  '#eae4fb',
  '#f6dfce',
]
</script>
<template>
  <svg
    viewBox="0 0 320 218"
    aria-hidden="true"
    :style="{ background: colors[index] || colors[0] }"
  >
    <ellipse cx="161" cy="185" rx="83" ry="7" fill="#243667" opacity=".10" />
    <g
      stroke="#233854"
      stroke-width="3"
      stroke-linejoin="round"
      stroke-linecap="round"
    >
      <g v-if="index === 1" transform="rotate(-12 160 110)">
        <path
          d="M96 131V99a64 64 0 1 1 128 0v32"
          fill="none"
          stroke-width="20"
        />
        <path
          d="M96 131V99a64 64 0 1 1 128 0v32"
          fill="none"
          stroke="#ebf1fb"
          stroke-width="14"
        />
        <path
          d="M106 73Q128 17 190 48"
          fill="none"
          stroke="white"
          stroke-width="5"
        />
        <g
          v-for="k in [1, -1]"
          :key="k"
          :transform="'translate(160 0) scale(' + k + ' 1) rotate(-12 60 140)'"
        >
          <rect x="27" y="103" width="36" height="78" rx="17" fill="#526785" />
          <rect x="46" y="99" width="38" height="80" rx="18" fill="#b4c6db" />
          <rect x="61" y="109" width="26" height="59" rx="12" fill="#f8fcff" />
          <path d="M70 126v17" stroke="#7c90ae" stroke-width="5" />
        </g>
      </g>
      <g v-else-if="index === 2" transform="rotate(9 160 110)">
        <rect x="79" y="49" width="39" height="22" rx="5" fill="#526176" />
        <rect x="201" y="55" width="21" height="18" rx="5" fill="#ef643b" />
        <rect x="65" y="64" width="190" height="111" rx="13" fill="#fff9ea" />
        <path d="M65 99h190v60H65z" fill="#465061" />
        <rect x="78" y="74" width="36" height="15" rx="4" fill="#9bb7c1" />
        <circle cx="222" cy="82" r="6" fill="#fd663d" />
        <circle
          v-for="(color, i) in ['#eee6da', '#88959e', '#192c41', '#426078']"
          :key="color"
          cx="169"
          cy="126"
          :r="47 - i * 9"
          :fill="color"
        />
        <circle cx="162" cy="119" r="7" stroke="none" fill="#bff5ff" />
      </g>
      <g v-else-if="index === 3" transform="rotate(-8 160 110)">
        <g
          v-for="(color, i) in ['#467ffc', '#ff8555', '#ffcf43']"
          :key="color"
          :transform="
            'translate(' + (i === 1 ? 16 : 0) + ' ' + (133 - i * 38) + ')'
          "
        >
          <path d="M90 0h144v35H90a17.5 17.5 0 0 1 0-35Z" fill="#fffef3" />
          <path
            d="M227 8H135v18h92M90 0h144v8H126v19h108v8H90a17.5 17.5 0 0 1 0-35Z"
            :fill="color"
          />
          <path d="M89 7v21m10-21v21m43-11h76" stroke-width="2" />
        </g>
        <path d="M180 102v33l10-9 10 9v-33" fill="#ef5e42" />
      </g>
      <g
        v-else-if="index === 4 || index === 6"
        :transform="index === 6 ? 'rotate(12 160 110)' : ''"
      >
        <g v-if="index === 4">
          <path
            d="M118 173h84q-1-16-34-16V91h-16v66q-33 0-34 16Z"
            fill="#f2a747"
          />
          <circle cx="160" cy="98" r="23" fill="#fffdf0" />
          <path d="M86 100a74 64 0 0 1 148 0Z" fill="#ffc334" />
          <path
            d="M112 77q7-16 26-21"
            fill="none"
            stroke="#fff6b5"
            stroke-width="8"
          />
          <path d="M211 100v32" />
          <circle cx="211" cy="135" r="5" fill="white" />
        </g>
        <g v-else>
          <rect x="128" y="29" width="64" height="43" rx="19" fill="#77b09b" />
          <rect x="116" y="52" width="88" height="133" rx="18" fill="#428a7d" />
          <rect x="114" y="48" width="92" height="31" rx="10" fill="#fff6e1" />
          <path d="M132 91v75" stroke="#7fbfac" stroke-width="9" />
          <path
            d="m168 111 6 13 14 2-11 10 3 14-12-7-13 7 3-14-10-10 14-2Z"
            fill="#fff1ac"
          />
        </g>
      </g>
      <g v-else-if="index === 5" transform="rotate(-24 160 110)">
        <circle cx="160" cy="110" r="76" fill="#ff8843" />
        <path
          d="M160 34v152M84 110h152M111 53q68 56 0 114M209 53q-68 56 0 114"
          fill="none"
          stroke-width="5"
        />
      </g>
      <g v-else-if="index === 7" transform="rotate(-14 160 110)">
        <rect x="49" y="66" width="222" height="101" rx="12" fill="#919cbd" />
        <rect x="49" y="59" width="222" height="101" rx="12" fill="#fafaff" />
        <g v-for="i in 4" :key="i">
          <rect
            v-for="j in 10"
            :key="j"
            :x="40 + j * 20"
            :y="49 + i * 21"
            width="17"
            height="17"
            rx="4"
            stroke-width="1.7"
            :fill="i + j === 2 ? '#ff9554' : j > 8 ? '#90acff' : 'white'"
          />
        </g>
        <rect x="100" y="133" width="97" height="17" rx="4" fill="#c6d6ff" />
      </g>
      <g v-else>
        <rect x="136" y="22" width="48" height="45" rx="20" fill="#4564a6" />
        <rect x="92" y="40" width="136" height="144" rx="36" fill="#5988e2" />
        <rect x="103" y="110" width="114" height="65" rx="18" fill="#89afea" />
        <path d="M105 130h109m-16 0v13" />
        <path d="m160 60 18 16-18 16-18-16z" fill="#ffba65" />
      </g>
    </g>
  </svg>
</template>
