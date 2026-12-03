<template>
  <el-dialog :model-value="modelValue" class="component-deployment-dialog" :title="singleAction ? `确认${operationLabel(singleAction)}组件` : '确认组件部署变更'" width="min(42rem, calc(100vw - 2rem))" top="1rem"
    :close-on-click-modal="false" :close-on-press-escape="!pending" :show-close="!pending"
    @update:model-value="value => !pending && $emit('update:modelValue', value)">
    <p v-if="singleAction === 'reinstall'">系统会先卸载再安装该组件，期间组件服务可能中断。</p>
    <p v-else-if="singleAction === 'uninstall'">卸载后组件服务将停止。</p>
    <p v-else>请核对本次变更。确认后将创建一个组件部署任务，执行以下部署、卸载及重装操作。</p>
    <div class="deployment-change-sections">
      <section v-for="action in visibleActions" :key="action" :aria-label="`待${operationLabel(action)}组件`">
        <h3 v-if="!singleAction">{{ operationLabel(action) }} <span>{{ itemsFor(action).length }}</span></h3>
        <p v-if="!itemsFor(action).length" class="deployment-empty">无</p>
        <ul v-else>
          <li v-for="item in itemsFor(action)" :key="item.key" :data-testid="`confirm-change-${item.key}`">
            <strong>{{ item.name }}</strong><small v-if="item.config_changed">配置已修改</small>
            <template v-if="action !== 'install' && !singleAction">
              <el-checkbox v-model="clearData[item.key]" :data-testid="`clear-component-data-${item.key}`"
                :disabled="pending || Boolean(dataClearRestriction(item.key))">清除 {{ item.name }} 的独占数据</el-checkbox>
              <small v-if="dataClearRestriction(item.key)">{{ dataClearRestriction(item.key) }}</small>
            </template>
          </li>
        </ul>
      </section>
    </div>
    <p v-if="singleAction" class="deployment-preservation">本次保留组件的持久化数据、Secret、ConfigMap 和 Helm 记录。</p>
    <p v-else class="deployment-preservation">默认保留 PVC/PV、全部 Secret/ConfigMap、宿主机数据及 Helm 记录。只有单独勾选的组件才会请求清除独占数据；共享或归属不明的数据会拒绝清除。</p>
    <p v-if="disabled && !pending" role="status">集群有任务正在执行，暂不能提交本次部署。</p>
    <p v-if="conflict" role="status">请取消并刷新页面后重新确认。</p>
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon role="alert" />
    <template #footer>
      <el-button data-testid="cancel-component-deployment" :disabled="pending" @click="$emit('update:modelValue', false)">取消</el-button>
      <el-button data-testid="confirm-component-deployment" :type="singleAction === 'uninstall' ? 'danger' : 'primary'" :loading="pending"
        :disabled="pending || disabled || conflict || !changes.length" @click="confirm">确认{{ singleAction ? operationLabel(singleAction) : '部署' }}</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
import { computed, reactive, watch } from 'vue';
import { dataClearRestriction, operationLabel } from './componentChanges';
const props = defineProps({ modelValue: Boolean, changes: { type: Array, default: () => [] }, singleAction: String,
  pending: Boolean, disabled: Boolean, conflict: Boolean, error: String });
const emit = defineEmits(['update:modelValue', 'confirm']);
const visibleActions = computed(() => props.singleAction ? [props.singleAction] : ['install', 'uninstall', 'reinstall']);
const clearData = reactive({});
watch(() => props.modelValue, visible => {
  if (visible) { Object.keys(clearData).forEach(key => delete clearData[key]); }
});
function itemsFor(action) { return props.changes.filter(item => item.action === action); }
function confirm() {
  if (props.pending || props.disabled || props.conflict || !props.changes.length) return;
  emit('confirm', Object.fromEntries(props.changes.map(item => [item.key,
    !props.singleAction && item.action !== 'install' && !dataClearRestriction(item.key) && Boolean(clearData[item.key])])));
}
</script>

<style scoped>
.component-deployment-dialog { display: flex; flex-direction: column; max-height: calc(100dvh - 2rem); margin-bottom: 1rem; }
:deep(.el-dialog__body) { min-height: 0; overflow-y: auto; }
:deep(.el-dialog__header), :deep(.el-dialog__footer) { flex-shrink: 0; }
.deployment-change-sections { display: grid; gap: 1rem; margin: 1.5rem 0; }
.deployment-change-sections section { border: 1px solid var(--el-border-color-light); border-radius: var(--el-border-radius-base); padding: 1rem; min-width: 0; }
.deployment-change-sections h3 { font-size: 1rem; margin: 0 0 .75rem; }
.deployment-change-sections h3 span { color: var(--kf-muted); font-weight: 400; margin-left: .5rem; }
.deployment-change-sections ul { list-style: none; padding: 0; margin: 0; }
.deployment-change-sections li { display: flex; flex-direction: column; align-items: flex-start; gap: .5rem; padding: .5rem 0; overflow-wrap: anywhere; }
.deployment-change-sections li + li { border-top: 1px solid var(--el-border-color-light); margin-top: .5rem; }
.deployment-change-sections .el-checkbox { height: auto; white-space: normal; align-items: flex-start; max-width: 100%; }
.deployment-change-sections :deep(.el-checkbox__label) { white-space: normal; overflow-wrap: anywhere; }
.deployment-preservation, .deployment-empty, small { color: var(--kf-muted); line-height: 1.65; }
.deployment-empty { margin: 0; }
</style>
