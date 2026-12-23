<script setup lang="ts">
export type IdeIconName =
  | 'more-vertical'
  | 'more-horizontal'
  | 'hide'
  | 'menu'
  | 'gear'
  | 'plus'
  | 'search'
  | 'refresh'
  | 'locate'
  | 'database'
  | 'folder'
  | 'folder-plus'
  | 'file-plus'
  | 'file-md'
  | 'file-sql'
  | 'snippets'
  | 'structure'
  | 'extensions'
  | 'services'
  | 'history'
  | 'plan'
  | 'split'
  | 'save'
  | 'format'
  | 'play'
  | 'play-outline'
  | 'play-all'
  | 'stop'
  | 'collapse-all'
  | 'dock-left'
  | 'dock-right'
  | 'sliders'
  | 'trash'
  | 'edit'
  | 'copy'
  | 'external'
  | 'check'
  | 'archive'
  | 'warning'
  | 'sparkle';

withDefaults(
  defineProps<{
    name: IdeIconName;
    size?: number;
  }>(),
  {
    size: 16,
  },
);
</script>

<template>
  <svg
    class="ide-icon"
    :width="size"
    :height="size"
    viewBox="0 0 16 16"
    fill="none"
    aria-hidden="true"
  >
    <!-- Vertical 3-dots (OpenIDEA ToolWindow Options ⋮) -->
    <template v-if="name === 'more-vertical'">
      <circle cx="8" cy="3.2" r="1.2" fill="currentColor" />
      <circle cx="8" cy="8" r="1.2" fill="currentColor" />
      <circle cx="8" cy="12.8" r="1.2" fill="currentColor" />
    </template>

    <!-- Horizontal 3-dots (OpenIDEA Row / Toolbar Overflow ⋯) -->
    <template v-else-if="name === 'more-horizontal'">
      <circle cx="3.2" cy="8" r="1.2" fill="currentColor" />
      <circle cx="8" cy="8" r="1.2" fill="currentColor" />
      <circle cx="12.8" cy="8" r="1.2" fill="currentColor" />
    </template>

    <!-- Hide Tool Window (—) -->
    <path
      v-else-if="name === 'hide'"
      d="M3.5 8h9"
      stroke="currentColor"
      stroke-width="1.5"
      stroke-linecap="round"
    />

    <!-- Main Menu Hamburger (≡) -->
    <path
      v-else-if="name === 'menu'"
      d="M2.6 4.2h10.8M2.6 8h10.8M2.6 11.8h10.8"
      stroke="currentColor"
      stroke-width="1.4"
      stroke-linecap="round"
    />

    <!-- Settings Gear (⚙) -->
    <template v-else-if="name === 'gear'">
      <circle cx="8" cy="8" r="2.2" stroke="currentColor" stroke-width="1.35" />
      <path
        d="M8 2.2v1.4M8 12.4v1.4M2.2 8h1.4M12.4 8h1.4M3.9 3.9l1 1M11.1 11.1l1 1M12.1 3.9l-1 1M4.9 11.1l-1 1"
        stroke="currentColor"
        stroke-width="1.35"
        stroke-linecap="round"
      />
    </template>

    <!-- SQL Script File Icon -->
    <template v-else-if="name === 'file-sql'">
      <ellipse cx="8" cy="4.4" rx="4.2" ry="1.6" stroke="currentColor" stroke-width="1.3" />
      <path d="M3.8 4.4v7.2c0 .9 1.88 1.6 4.2 1.6s4.2-.7 4.2-1.6V4.4" stroke="currentColor" stroke-width="1.3" />
      <path d="M3.8 8c0 .9 1.88 1.6 4.2 1.6s4.2-.7 4.2-1.6" stroke="currentColor" stroke-width="1.2" />
    </template>

    <!-- History Clock -->
    <template v-else-if="name === 'history'">
      <circle cx="8" cy="8" r="5.1" stroke="currentColor" stroke-width="1.35" />
      <path d="M8 5.2V8l2.2 1.3" stroke="currentColor" stroke-width="1.35" stroke-linecap="round" stroke-linejoin="round" />
    </template>

    <!-- Explain Plan / Tree -->
    <template v-else-if="name === 'plan'">
      <rect x="2.4" y="2.6" width="4.2" height="3" rx="0.7" stroke="currentColor" stroke-width="1.25" />
      <rect x="9.4" y="2.6" width="4.2" height="3" rx="0.7" stroke="currentColor" stroke-width="1.25" />
      <rect x="5.9" y="10.4" width="4.2" height="3" rx="0.7" stroke="currentColor" stroke-width="1.25" />
      <path d="M4.5 5.6v2.2h7V5.6M8 7.8v2.6" stroke="currentColor" stroke-width="1.25" stroke-linecap="round" stroke-linejoin="round" />
    </template>

    <!-- Green Outline Play (OpenIDEA Run ▷) -->
    <path
      v-else-if="name === 'play-outline'"
      d="M4.4 3.1L12.6 8l-8.2 4.9V3.1Z"
      stroke="currentColor"
      stroke-width="1.4"
      stroke-linejoin="round"
    />

    <!-- Run All (▷|) -->
    <template v-else-if="name === 'play-all'">
      <path d="M3.4 3.4L10.2 8l-6.8 4.6V3.4Z" stroke="currentColor" stroke-width="1.35" stroke-linejoin="round" />
      <path d="M12.4 3.6v8.8" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" />
    </template>

    <!-- Plus -->
    <path
      v-else-if="name === 'plus'"
      d="M8 3.2v9.6M3.2 8h9.6"
      stroke="currentColor"
      stroke-width="1.45"
      stroke-linecap="round"
    />

    <!-- Search -->
    <template v-else-if="name === 'search'">
      <circle cx="7.2" cy="7.2" r="4.3" stroke="currentColor" stroke-width="1.4" />
      <path d="M10.5 10.5l2.8 2.8" stroke="currentColor" stroke-width="1.45" stroke-linecap="round" />
    </template>

    <!-- Refresh -->
    <template v-else-if="name === 'refresh'">
      <path
        d="M12.8 6.4A5 5 0 0 0 3.7 5.2M3.2 9.6a5 5 0 0 0 9.1 1.2"
        stroke="currentColor"
        stroke-width="1.35"
        stroke-linecap="round"
      />
      <path
        d="M12.9 3.6v2.9h-2.9M3.1 12.4V9.5H6"
        stroke="currentColor"
        stroke-width="1.35"
        stroke-linecap="round"
        stroke-linejoin="round"
      />
    </template>

    <!-- Locate / Target -->
    <template v-else-if="name === 'locate'">
      <circle cx="8" cy="8" r="4.2" stroke="currentColor" stroke-width="1.35" />
      <circle cx="8" cy="8" r="1.2" fill="currentColor" />
      <path d="M8 1.8v2M8 12.2v2M1.8 8h2M12.2 8h2" stroke="currentColor" stroke-width="1.3" stroke-linecap="round" />
    </template>

    <!-- Database -->
    <template v-else-if="name === 'database'">
      <ellipse cx="8" cy="4.1" rx="4.8" ry="1.8" stroke="currentColor" stroke-width="1.35" />
      <path
        d="M3.2 4.1v7.8c0 1 2.15 1.8 4.8 1.8s4.8-.8 4.8-1.8V4.1"
        stroke="currentColor"
        stroke-width="1.35"
      />
      <path
        d="M3.2 8c0 1 2.15 1.8 4.8 1.8s4.8-.8 4.8-1.8"
        stroke="currentColor"
        stroke-width="1.25"
      />
    </template>

    <!-- Folder -->
    <path
      v-else-if="name === 'folder'"
      d="M2.2 4.4c0-.66.54-1.2 1.2-1.2h2.85l1.25 1.4h5.1c.66 0 1.2.54 1.2 1.2v5.8c0 .66-.54 1.2-1.2 1.2H3.4c-.66 0-1.2-.54-1.2-1.2V4.4Z"
      stroke="currentColor"
      stroke-width="1.35"
      stroke-linejoin="round"
    />

    <!-- Folder Plus -->
    <template v-else-if="name === 'folder-plus'">
      <path
        d="M2.2 4.4c0-.66.54-1.2 1.2-1.2h2.85l1.25 1.4h5.1c.66 0 1.2.54 1.2 1.2v5.8c0 .66-.54 1.2-1.2 1.2H3.4c-.66 0-1.2-.54-1.2-1.2V4.4Z"
        stroke="currentColor"
        stroke-width="1.35"
        stroke-linejoin="round"
      />
      <path d="M8 6.8v3.6M6.2 8.6h3.6" stroke="currentColor" stroke-width="1.35" stroke-linecap="round" />
    </template>

    <!-- File Plus (New SQL Script) -->
    <template v-else-if="name === 'file-plus'">
      <path
        d="M4 2.4h5.2l2.8 2.8v8.4a.8.8 0 0 1-.8.8H4a.8.8 0 0 1-.8-.8V3.2a.8.8 0 0 1 .8-.8Z"
        stroke="currentColor"
        stroke-width="1.35"
        stroke-linejoin="round"
      />
      <path d="M9.2 2.4v2.8H12" stroke="currentColor" stroke-width="1.25" stroke-linejoin="round" />
      <path d="M8 7.5v3.6M6.2 9.3h3.6" stroke="currentColor" stroke-width="1.35" stroke-linecap="round" />
    </template>

    <!-- File Markdown -->
    <template v-else-if="name === 'file-md'">
      <path
        d="M4 2.4h5.2l2.8 2.8v8.4a.8.8 0 0 1-.8.8H4a.8.8 0 0 1-.8-.8V3.2a.8.8 0 0 1 .8-.8Z"
        stroke="currentColor"
        stroke-width="1.35"
        stroke-linejoin="round"
      />
      <path d="M5.4 10.6V7.6l1.35 1.65L8.1 7.6v3M10.2 7.6v3" stroke="currentColor" stroke-width="1.2" stroke-linecap="round" stroke-linejoin="round" />
    </template>

    <!-- Snippets / Code -->
    <path
      v-else-if="name === 'snippets'"
      d="M5.5 4.8L2.5 8l3 3.2M10.5 4.8L13.5 8l-3 3.2M8.8 3.6l-1.6 8.8"
      stroke="currentColor"
      stroke-width="1.35"
      stroke-linecap="round"
      stroke-linejoin="round"
    />

    <!-- Structure -->
    <template v-else-if="name === 'structure'">
      <rect x="2.5" y="2.6" width="4" height="3" rx="0.8" stroke="currentColor" stroke-width="1.3" />
      <rect x="9.5" y="6.5" width="4" height="3" rx="0.8" stroke="currentColor" stroke-width="1.3" />
      <rect x="9.5" y="10.8" width="4" height="3" rx="0.8" stroke="currentColor" stroke-width="1.3" />
      <path d="M4.5 5.6v6.7h5M4.5 8h5" stroke="currentColor" stroke-width="1.3" stroke-linecap="round" stroke-linejoin="round" />
    </template>

    <!-- Extensions / Puzzle -->
    <template v-else-if="name === 'extensions'">
      <rect x="2.6" y="2.6" width="4.6" height="4.6" rx="1" stroke="currentColor" stroke-width="1.3" />
      <rect x="8.8" y="2.6" width="4.6" height="4.6" rx="1" stroke="currentColor" stroke-width="1.3" />
      <rect x="2.6" y="8.8" width="4.6" height="4.6" rx="1" stroke="currentColor" stroke-width="1.3" />
      <path d="M11.1 8.8v4.6M8.8 11.1h4.6" stroke="currentColor" stroke-width="1.35" stroke-linecap="round" />
    </template>

    <!-- Services / Bottom Panel -->
    <template v-else-if="name === 'services'">
      <rect x="2.2" y="2.8" width="11.6" height="10.4" rx="1.6" stroke="currentColor" stroke-width="1.35" />
      <path d="M2.4 9h11.2" stroke="currentColor" stroke-width="1.35" />
    </template>

    <!-- Split Editor -->
    <template v-else-if="name === 'split'">
      <rect x="2.2" y="2.8" width="11.6" height="10.4" rx="1.5" stroke="currentColor" stroke-width="1.35" />
      <path d="M8 2.8v10.4" stroke="currentColor" stroke-width="1.35" />
    </template>

    <!-- Save -->
    <template v-else-if="name === 'save'">
      <path
        d="M3 3.2a.8.8 0 0 1 .8-.8h6.9l2.3 2.3v8.1a.8.8 0 0 1-.8.8H3.8a.8.8 0 0 1-.8-.8V3.2Z"
        stroke="currentColor"
        stroke-width="1.35"
        stroke-linejoin="round"
      />
      <path d="M5.4 2.4v3.4h4.6V2.4M5.4 13.6V9.4h5.2v4.2" stroke="currentColor" stroke-width="1.25" />
    </template>

    <!-- Format -->
    <path
      v-else-if="name === 'format'"
      d="M2.6 4h10.8M4.6 7h8.8M2.6 10h6.8M4.6 13h6.8"
      stroke="currentColor"
      stroke-width="1.35"
      stroke-linecap="round"
    />

    <!-- Play -->
    <path
      v-else-if="name === 'play'"
      d="M4.6 3.3L12.6 8l-8 4.7V3.3Z"
      fill="currentColor"
    />

    <!-- Stop -->
    <rect
      v-else-if="name === 'stop'"
      x="3.6"
      y="3.6"
      width="8.8"
      height="8.8"
      rx="1.4"
      fill="currentColor"
    />

    <!-- Collapse All -->
    <path
      v-else-if="name === 'collapse-all'"
      d="M5 4.2L8 6.8l3-2.6M5 11.8L8 9.2l3 2.6"
      stroke="currentColor"
      stroke-width="1.4"
      stroke-linecap="round"
      stroke-linejoin="round"
    />

    <!-- Dock Left -->
    <template v-else-if="name === 'dock-left'">
      <rect x="2.2" y="2.8" width="11.6" height="10.4" rx="1.5" stroke="currentColor" stroke-width="1.35" />
      <path d="M6.2 2.8v10.4" stroke="currentColor" stroke-width="1.35" />
    </template>

    <!-- Dock Right -->
    <template v-else-if="name === 'dock-right'">
      <rect x="2.2" y="2.8" width="11.6" height="10.4" rx="1.5" stroke="currentColor" stroke-width="1.35" />
      <path d="M9.8 2.8v10.4" stroke="currentColor" stroke-width="1.35" />
    </template>

    <!-- Sliders / Settings -->
    <template v-else-if="name === 'sliders'">
      <path d="M2.6 4.5h10.8M2.6 8h10.8M2.6 11.5h10.8" stroke="currentColor" stroke-width="1.3" stroke-linecap="round" />
      <circle cx="5.4" cy="4.5" r="1.4" fill="var(--bg-island, #fff)" stroke="currentColor" stroke-width="1.3" />
      <circle cx="10.6" cy="8" r="1.4" fill="var(--bg-island, #fff)" stroke="currentColor" stroke-width="1.3" />
      <circle cx="6.8" cy="11.5" r="1.4" fill="var(--bg-island, #fff)" stroke="currentColor" stroke-width="1.3" />
    </template>

    <!-- Trash -->
    <template v-else-if="name === 'trash'">
      <path d="M3 4.4h10M6.2 2.6h3.6M4.4 4.4l.6 8.4a.9.9 0 0 0 .9.8h4.2a.9.9 0 0 0 .9-.8l.6-8.4" stroke="currentColor" stroke-width="1.35" stroke-linecap="round" stroke-linejoin="round" />
    </template>

    <!-- Edit / Rename -->
    <path
      v-else-if="name === 'edit'"
      d="M11.3 2.7l2 2-7.5 7.5-2.6.6.6-2.6 7.5-7.5Z"
      stroke="currentColor"
      stroke-width="1.35"
      stroke-linejoin="round"
    />

    <!-- Copy -->
    <template v-else-if="name === 'copy'">
      <rect x="5.4" y="5.4" width="7.6" height="8" rx="1.2" stroke="currentColor" stroke-width="1.3" />
      <path d="M10.6 5.4V3.8a1.2 1.2 0 0 0-1.2-1.2H4.2A1.2 1.2 0 0 0 3 3.8v5.6a1.2 1.2 0 0 0 1.2 1.2h1.2" stroke="currentColor" stroke-width="1.3" />
    </template>

    <!-- External / Reveal -->
    <template v-else-if="name === 'external'">
      <path d="M9.5 2.8h3.7v3.7M13.2 2.8L7.8 8.2" stroke="currentColor" stroke-width="1.35" stroke-linecap="round" stroke-linejoin="round" />
      <path d="M11.8 9.2v3.1a.9.9 0 0 1-.9.9H3.7a.9.9 0 0 1-.9-.9V5.1a.9.9 0 0 1 .9-.9h3.1" stroke="currentColor" stroke-width="1.35" stroke-linecap="round" />
    </template>

    <!-- Check -->
    <path
      v-else-if="name === 'check'"
      d="M3.4 8.2l3 3.1 6.2-6.4"
      stroke="currentColor"
      stroke-width="1.55"
      stroke-linecap="round"
      stroke-linejoin="round"
    />

    <!-- Archive -->
    <template v-else-if="name === 'archive'">
      <rect x="2.4" y="3" width="11.2" height="3" rx="0.8" stroke="currentColor" stroke-width="1.3" />
      <path d="M3.4 6v6.2a1 1 0 0 0 1 1h7.2a1 1 0 0 0 1-1V6M6.5 8.8h3" stroke="currentColor" stroke-width="1.3" stroke-linecap="round" />
    </template>

    <!-- Warning -->
    <template v-else-if="name === 'warning'">
      <path d="M8 2.6L13.8 13H2.2L8 2.6Z" stroke="currentColor" stroke-width="1.35" stroke-linejoin="round" />
      <path d="M8 6.4v3.2" stroke="currentColor" stroke-width="1.35" stroke-linecap="round" />
      <circle cx="8" cy="11.2" r="0.7" fill="currentColor" />
    </template>

    <!-- Sparkle / AI / Tools -->
    <path
      v-else-if="name === 'sparkle'"
      d="M8 2l1.4 4.1L13.5 7.5 9.4 8.9 8 13 6.6 8.9 2.5 7.5l4.1-1.4L8 2Z"
      stroke="currentColor"
      stroke-width="1.3"
      stroke-linejoin="round"
    />
  </svg>
</template>
