import en from 'element-plus/es/locale/lang/en'
import zhCn from 'element-plus/es/locale/lang/zh-cn'

const locales = {
  'zh-CN': zhCn,
  'en-US': en
}

export function getElementPlusLocale(locale) {
  return locales[locale] || zhCn
}
