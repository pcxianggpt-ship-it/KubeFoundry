<template>
  <ol class="deployment-unit-list" :aria-label="ariaLabel">
    <li v-for="(unit, index) in units" :key="unit.key" class="deployment-unit" :class="`execution-tone--${executionStatusTone(unit.summary.status)}`" :data-state="unit.summary.status">
      <button
        type="button"
        class="deployment-unit-toggle"
        :class="[`deployment-unit-toggle--${unit.summary.status}`, { 'is-active-unit': unit.steps.some(step => step.id === selectedId) }]"
        :data-testid="`deployment-unit-${unit.key}`"
        :aria-expanded="isExpanded(unit.key)"
        :aria-controls="`deployment-unit-steps-${unit.key}`"
        @click="toggle(unit.key)"
      >
        <span class="deployment-unit-index" aria-hidden="true">{{ index + 1 }}</span>
        <span class="deployment-unit-copy">
          <strong :title="unit.name">{{ unit.name }}</strong>
          <small v-if="checkable">已选 {{ unit.steps.filter(step => checkedKeys.includes(step.key)).length }} / {{ unit.steps.length }} 个步骤</small>
          <small v-else-if="unit.summary.description">{{ unit.summary.description }}</small>
          <small v-else-if="unit.summary.status === 'planned'">{{ unit.summary.total }} 个步骤</small>
          <small v-else>{{ unit.summary.completed }} / {{ unit.summary.total }} 步骤</small>
        </span>
        <span v-if="unit.summary.status !== 'planned'" class="deployment-unit-status">
          <StepStatusIcon :status="unit.summary.status" />
          <span>{{ unit.summary.label === '成功' ? '已完成' : unit.summary.label }}</span>
        </span>
        <ArrowDown class="deployment-unit-chevron" aria-hidden="true" />
      </button>
      <ol
        v-show="isExpanded(unit.key)"
        :id="`deployment-unit-steps-${unit.key}`"
        class="job-stage-list deployment-unit-steps"
        :aria-label="`${unit.name}步骤`"
      >
        <li v-for="step in unit.steps" :key="step.id ?? step.key">
          <button
            v-if="selectable"
            type="button"
            :data-testid="`job-stage-${step.id ?? step.key}`"
            :class="{ 'is-selected': step.id === selectedId, 'is-failed': ['failed', 'interrupted'].includes(step.status) }"
            :aria-current="step.id === selectedId ? 'step' : undefined"
            :data-status="executionStatusTone(step.status, step.status_reason)"
            :data-state="step.status || 'planned'"
            @click.stop="$emit('select', step.id)"
          >
            <StepStatusIcon :status="step.status" :reason="step.status_reason" />
            <span class="job-stage-copy"><strong>{{ step.name }}</strong></span>
            <span class="job-stage-status" :class="`execution-tone--${executionStatusTone(step.status, step.status_reason)}`">{{ step.status_label || stepLabel(step) }}</span>
          </button>
          <div v-else class="job-stage-plan-item" :class="{ 'job-stage-plan-item--checkable': checkable }">
            <StepStatusIcon />
            <span class="job-stage-copy"><strong>{{ step.name }}</strong><small>{{ targetScopeLabel(step.target_scope) }}</small></span>
            <span v-if="checkable" class="job-stage-plan-actions">
              <span v-if="!checkedKeys.includes(step.key)" class="job-stage-status">本次跳过</span>
              <el-checkbox
                class="job-stage-plan-checkbox"
                :data-testid="`check-step-${step.key}`"
                :model-value="checkedKeys.includes(step.key)"
                :disabled="disabled"
                :aria-label="`执行${step.name}`"
                @change="checked => checkSteps([step.key], checked)"
              />
            </span>
          </div>
        </li>
      </ol>
    </li>
  </ol>
</template>

<script setup>
import { ref, watch } from 'vue';
import { ElCheckbox } from 'element-plus';
import { ArrowDown } from '@element-plus/icons-vue';
import { executionStatusTone, stepStatusLabel } from './jobStatus';
import StepStatusIcon from './StepStatusIcon.vue';

const props = defineProps({
  units: { type: Array, default: () => [] },
  selectedId: { type: [String, Number], default: '' },
  selectable: { type: Boolean, default: true },
  checkable: { type: Boolean, default: false },
  checkedKeys: { type: Array, default: () => [] },
  disabled: { type: Boolean, default: false },
  ariaLabel: { type: String, default: '部署单元' }
});
const emit = defineEmits(['select', 'update:checkedKeys']);

function checkSteps(keys, checked) {
  const next = new Set(props.checkedKeys);
  keys.forEach(key => checked ? next.add(key) : next.delete(key));
  emit('update:checkedKeys', props.units.flatMap(unit => unit.steps).map(step => step.key).filter(key => next.has(key)));
}

const expandedKey = ref('');
let initialized = false;

watch(() => props.units, (units) => {
  const active = units.find((unit) => unit.steps.some((step) => step.id === props.selectedId))
    || units.find((unit) => unit.summary.status === 'running')
    || units.find((unit) => unit.summary.status === 'failed');
  if (!initialized) {
    expandedKey.value = active?.key || '';
    initialized = true;
  } else if (!units.some((unit) => unit.key === expandedKey.value)) {
    expandedKey.value = '';
  }
}, { immediate: true, deep: true });

watch(() => props.selectedId, (selectedId) => {
  const selectedUnit = props.units.find((unit) => unit.steps.some((step) => step.id === selectedId));
  if (selectedUnit) expandedKey.value = selectedUnit.key;
});

function isExpanded(key) { return expandedKey.value === key; }
function toggle(key) {
  expandedKey.value = expandedKey.value === key ? '' : key;
}
function stepLabel(step) {
  return step.status ? stepStatusLabel(step.status, step.status_reason) : targetScopeLabel(step.target_scope);
}
function targetScopeLabel(scope) {
  return ({
    all_nodes: '所有节点', all_k8s_nodes: '全部 Kubernetes 节点', primary_control_plane: '主控制节点',
    other_control_planes: '其他控制节点', non_primary_k8s_nodes: '非主控 Kubernetes 节点',
    workers: '工作节点', registry: '镜像仓库节点', nfs_server: 'NFS 服务节点'
  })[scope] || '按计划执行';
}
</script>

<style scoped>
.job-stage-plan-item.job-stage-plan-item--checkable { grid-template-columns: 20px minmax(0, 1fr) auto; }
.job-stage-plan-actions { display: flex; align-items: center; justify-self: end; gap: 12px; }
.job-stage-plan-checkbox {
  --el-checkbox-border-radius: 6px;
  --el-checkbox-input-border: 1.5px solid var(--el-text-color-placeholder);
  --el-checkbox-checked-bg-color: var(--el-color-primary);
  --el-checkbox-checked-input-border-color: var(--el-color-primary);
  justify-content: center;
  width: 44px;
  height: 44px;
  margin: 0;
}
.job-stage-plan-checkbox :deep(.el-checkbox__inner) { width: 22px; height: 22px; border-radius: 6px; }
.job-stage-plan-checkbox :deep(.el-checkbox__inner::after) {
  width: 5px;
  height: 9px;
  border-width: 2px;
  top: 50%;
  left: 50%;
  transform: translate(-50%, -60%) rotate(45deg) scaleY(0);
}
.job-stage-plan-checkbox :deep(.el-checkbox__input.is-checked .el-checkbox__inner::after) {
  transform: translate(-50%, -60%) rotate(45deg) scaleY(1);
}
.job-stage-plan-checkbox :deep(.el-checkbox__input:has(.el-checkbox__original:focus-visible) .el-checkbox__inner) {
  outline: 2px solid var(--el-color-primary);
  outline-offset: 3px;
}
@media (max-width: 520px) {
  .job-stage-plan-item.job-stage-plan-item--checkable { grid-template-columns: 20px minmax(0, 1fr) 44px; column-gap: 12px; }
  .job-stage-plan-actions { display: contents; }
  .job-stage-plan-checkbox { grid-column: 3; grid-row: 1 / 3; }
  .job-stage-plan-actions .job-stage-status { grid-column: 2; grid-row: 2; justify-self: start; text-align: left; }
}
</style>
