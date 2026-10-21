<template>
  <section class="external-registries" aria-labelledby="external-registries-title">
    <div class="external-registries__heading">
      <div><h3 id="external-registries-title">外部镜像仓库</h3><p>可追加多个直连仓库，地址仅包含协议、主机名和可选端口。</p></div>
      <el-button data-testid="add-external-registry" :disabled="disabled || modelValue.length >= 64" @click="add">添加仓库</el-button>
    </div>
    <p v-if="!modelValue.length" class="external-registries__empty">尚未添加外部仓库</p>
    <div v-for="(registry, index) in modelValue" :key="index" class="external-registries__row">
      <el-form-item :label="`仓库 ${index + 1} 地址`" class="external-registries__address">
        <el-input :data-testid="`external-registry-address-${index}`" :model-value="registry.address" :disabled="disabled"
          :aria-label="`仓库 ${index + 1} 地址`" placeholder="https://harbor.example.com:5443" @update:model-value="update(index, { address: $event })" />
      </el-form-item>
      <el-checkbox :model-value="registry.skip_verify" :disabled="disabled || !registry.address?.trim().startsWith('https://')"
        :aria-label="`仓库 ${index + 1} 跳过证书校验`" @update:model-value="update(index, { skip_verify: $event })">跳过证书校验</el-checkbox>
      <el-button :data-testid="`remove-external-registry-${index}`" :disabled="disabled" :aria-label="`删除仓库 ${index + 1}`" @click="remove(index)">删除</el-button>
    </div>
    <p v-if="modelValue.some(item => item.skip_verify)" class="external-registries__hint">已跳过证书校验的 HTTPS 仓库将不验证服务端证书。</p>
  </section>
</template>
<script setup>
const props = defineProps({ modelValue: { type: Array, default: () => [] }, disabled: Boolean });
const emit = defineEmits(['update:modelValue']);
function add() { emit('update:modelValue', [...props.modelValue, { address: '', skip_verify: false }]); }
function remove(index) { emit('update:modelValue', props.modelValue.filter((_, current) => current !== index)); }
function update(index, changes) {
  emit('update:modelValue', props.modelValue.map((item, current) => {
    if (current !== index) return item;
    const next = { ...item, ...changes };
    if (!next.address.trim().startsWith('https://')) next.skip_verify = false;
    return next;
  }));
}
</script>
<style scoped>
.external-registries { margin-top: 1.5rem; }
.external-registries__heading { display: flex; align-items: center; justify-content: space-between; gap: 1rem; margin-bottom: 1rem; }
.external-registries h3 { margin: 0 0 .5rem; }
.external-registries p { color: var(--el-text-color-secondary); margin: 0; line-height: 1.6; }
.external-registries__row { display: flex; gap: 1rem; align-items: center; margin-bottom: .5rem; }
.external-registries__address { flex: 1; min-width: 0; }
.external-registries__empty, .external-registries__hint { padding-bottom: 1rem; }
@media (max-width: 640px) {
  .external-registries__heading { align-items: flex-start; }
  .external-registries__row { flex-wrap: wrap; gap: .5rem; margin-bottom: 1.5rem; }
  .external-registries__address { flex-basis: 100%; margin-bottom: 0; }
}
</style>
