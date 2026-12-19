ALTER TABLE sys_oper_log ADD COLUMN trace_id VARCHAR(32);
COMMENT ON COLUMN sys_oper_log.trace_id IS '请求追踪号，历史记录及无请求上下文的任务可为空';
CREATE INDEX ix_sys_oper_log_trace ON sys_oper_log (trace_id) WHERE trace_id IS NOT NULL;
