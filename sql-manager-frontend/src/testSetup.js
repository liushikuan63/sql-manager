import { config } from '@vue/test-utils'
import tableScroll from './directives/tableScroll'

config.global.directives['table-scroll'] = tableScroll
