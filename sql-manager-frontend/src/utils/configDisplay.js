function builtinKey(configKey, suffix) {
  return `config.items.${configKey}.${suffix}`
}

export function configLabel(config, t, te) {
  const key = builtinKey(config.configKey, 'label')
  return te(key) ? t(key) : (config.configLabel || config.configKey)
}

export function configDescription(config, t, te) {
  const key = builtinKey(config.configKey, 'description')
  return te(key) ? t(key) : (config.description || '')
}

export function configOptionLabel(configKey, value, t, te, fallback = value) {
  const key = builtinKey(configKey, `options.${value}`)
  return te(key) ? t(key) : String(fallback)
}
