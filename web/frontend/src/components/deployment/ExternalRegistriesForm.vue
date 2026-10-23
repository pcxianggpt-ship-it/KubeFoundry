<template>
  <section class="external-registries" aria-labelledby="external-registries-title">
    <div class="external-registries__heading">
      <div><h3 id="external-registries-title">外部镜像仓库</h3><p>可追加多个直连仓库，地址仅包含协议、主机名和可选端口。</p></div>
      <el-button data-testid="add-external-registry" :disabled="disabled || modelValue.length >= 64" @click="add">添加仓库</el-button>
    </div>
    <p v-if="!modelValue.length" class="external-registries__empty">尚未添加外部仓库</p>
    <div v-for="(registry, index) in modelValue" :key="registry.draft_key" class="external-registries__row">
      <div class="external-registries__main">
        <el-form-item :label="`仓库 ${index + 1} 地址`" class="external-registries__address">
          <el-input :data-testid="`external-registry-address-${index}`" :model-value="registry.address" :disabled="disabled"
            :aria-label="`仓库 ${index + 1} 地址`" placeholder="https://harbor.example.com:5443" @update:model-value="update(index, { address: $event })" />
        </el-form-item>
        <div class="external-registries__actions">
          <el-checkbox :data-testid="`external-registry-skip-verify-${index}`" :model-value="registry.skip_verify"
            :disabled="disabled || !registry.address?.trim().startsWith('https://')" :aria-label="`仓库 ${index + 1} 跳过证书校验`"
            @update:model-value="update(index, { skip_verify: $event })">跳过证书校验</el-checkbox>
          <el-checkbox :data-testid="`external-registry-auth-${index}`" :model-value="registry.auth_enabled" :disabled="disabled"
            :aria-label="`仓库 ${index + 1} 需要登录`" @update:model-value="update(index, { auth_enabled: $event })">需要登录</el-checkbox>
          <el-button :data-testid="`remove-external-registry-${index}`" :disabled="disabled" :aria-label="`删除仓库 ${index + 1}`" @click="remove(index)">删除</el-button>
        </div>
      </div>
      <div v-if="registry.auth_enabled" class="external-registries__credentials">
        <el-form-item :label="`仓库 ${index + 1} 用户名`" :for="`${registry.draft_key}-username`">
          <el-input :id="`${registry.draft_key}-username`" :data-testid="`external-registry-username-${index}`"
            :model-value="registry.username" :disabled="disabled" maxlength="256" autocomplete="off"
            :aria-label="`仓库 ${index + 1} 用户名`" :aria-describedby="`${registry.draft_key}-auth-hint`"
            placeholder="请输入用户名" @update:model-value="update(index, { username: $event })" />
        </el-form-item>
        <el-form-item :label="`仓库 ${index + 1} 密码`" :for="`${registry.draft_key}-password`">
          <el-input :id="`${registry.draft_key}-password`" :data-testid="`external-registry-password-${index}`"
            :model-value="registry.password" :disabled="disabled" type="password" maxlength="1024" autocomplete="new-password"
            :aria-label="`仓库 ${index + 1} 密码`" :aria-describedby="`${registry.draft_key}-auth-hint`"
            placeholder="请输入密码" @update:model-value="update(index, { password: $event })" />
        </el-form-item>
        <p :id="`${registry.draft_key}-auth-hint`" class="external-registries__auth-hint">
          {{ canPreserveRegistryCredentials(registry) ? '已配置登录信息，留空保留；更换时填写用户名和密码' : registry.has_credentials ? '仓库地址已变更，请填写用户名和密码' : '请填写用户名和密码，密码保存后不再显示' }}
        </p>
      </div>
    </div>
    <p v-if="modelValue.some(item => item.skip_verify)" class="external-registries__hint">已跳过证书校验的 HTTPS 仓库将不验证服务端证书。</p>
  </section>
</template>
<script setup>
import { canPreserveRegistryCredentials, createExternalRegistryDraft, isSameRegistryAddress } from './externalRegistries';
const props = defineProps({ modelValue: { type: Array, default: () => [] }, disabled: Boolean });
const emit = defineEmits(['update:modelValue']);
function add() {
  if (props.disabled || props.modelValue.length >= 64) return;
  emit('update:modelValue', [...props.modelValue, createExternalRegistryDraft()]);
}
function remove(index) {
  if (props.disabled) return;
  emit('update:modelValue', props.modelValue.filter((_, current) => current !== index));
}
function update(index, changes) {
  if (props.disabled) return;
  emit('update:modelValue', props.modelValue.map((item, current) => {
    if (current !== index) return item;
    const next = { ...item, ...changes };
    if ('address' in changes && !isSameRegistryAddress(item.address, next.address)) {
      next.username = '';
      next.password = '';
    }
    if (!next.address.trim().startsWith('https://')) next.skip_verify = false;
    if (!next.auth_enabled) {
      next.username = '';
      next.password = '';
    }
    return next;
  }));
}
</script>
<style scoped>
.external-registries { margin-top: 1.5rem; }
.external-registries__heading { display: flex; align-items: center; justify-content: space-between; gap: 1rem; margin-bottom: 1rem; }
.external-registries h3 { margin: 0 0 .5rem; }
.external-registries p { color: var(--el-text-color-secondary); margin: 0; line-height: 1.6; }
.external-registries__row { padding: .75rem 0; border-top: 1px solid var(--el-border-color-lighter); }
.external-registries__main { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 1rem; align-items: end; }
.external-registries__address { min-width: 0; margin-bottom: 0; }
.external-registries__actions { display: flex; align-items: center; gap: 1rem; min-height: 2rem; }
.external-registries__actions .el-checkbox { margin-right: 0; }
.external-registries__credentials { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: .5rem 1rem; margin-top: .75rem; }
.external-registries__credentials .el-form-item { min-width: 0; margin-bottom: 0; }
.external-registries__auth-hint { grid-column: 1 / -1; font-size: .875rem; }
.external-registries__empty, .external-registries__hint { padding-bottom: 1rem; }
@media (max-width: 768px) {
  .external-registries__heading { align-items: flex-start; }
  .external-registries__main { grid-template-columns: minmax(0, 1fr); gap: .5rem; }
  .external-registries__actions { flex-wrap: wrap; gap: .5rem 1rem; }
}
@media (max-width: 480px) {
  .external-registries__credentials { grid-template-columns: minmax(0, 1fr); }
}
</style>
